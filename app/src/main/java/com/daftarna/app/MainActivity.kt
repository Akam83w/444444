package com.daftarna.app

import android.os.Bundle
import android.Manifest
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { DaftarnaApp(DaftarnaDatabase.get(this)) }
    }
}

@Entity(tableName = "customers", indices = [Index(value = ["name"], unique = true)])
data class Customer(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String, val createdAt: Long = System.currentTimeMillis(), val notes: String = "", val phone: String = "")

@Entity(tableName = "entries", foreignKeys = [ForeignKey(entity = Customer::class, parentColumns = ["id"], childColumns = ["customerId"], onDelete = ForeignKey.CASCADE)], indices = [Index("customerId"), Index("createdAt")])
data class LedgerEntry(@PrimaryKey(autoGenerate = true) val id: Long = 0, val customerId: Long, val amount: Long, val type: String, val note: String = "", val createdAt: Long = System.currentTimeMillis())

data class CustomerBalance(val id: Long, val name: String, val balance: Long, val notes: String, val phone: String)

@Dao
interface LedgerDao {
    @Query("""
        SELECT c.id AS id, c.name AS name, c.notes AS notes, c.phone AS phone,
        COALESCE(SUM(CASE WHEN e.type = 'DEBT' THEN e.amount ELSE -e.amount END), 0) AS balance
        FROM customers c LEFT JOIN entries e ON e.customerId = c.id
        GROUP BY c.id, c.name, c.notes, c.phone ORDER BY c.name COLLATE NOCASE
    """)
    fun observeCustomers(): kotlinx.coroutines.flow.Flow<List<CustomerBalance>>
    @Query("SELECT * FROM customers WHERE name = :name COLLATE NOCASE LIMIT 1") suspend fun findByName(name: String): Customer?
    @Insert suspend fun insertCustomer(customer: Customer): Long
    @Insert suspend fun insertEntry(entry: LedgerEntry)
    @Query("UPDATE customers SET notes = :notes WHERE id = :customerId") suspend fun updateCustomerNotes(customerId: Long, notes: String)
    @Query("UPDATE customers SET phone = :phone WHERE id = :customerId") suspend fun updateCustomerPhone(customerId: Long, phone: String)
    @Query("UPDATE customers SET name = :name, phone = :phone WHERE id = :customerId") suspend fun updateCustomer(name: String, phone: String, customerId: Long)
    @Query("DELETE FROM customers WHERE id = :customerId") suspend fun deleteCustomer(customerId: Long)
    @Query("SELECT * FROM entries WHERE customerId = :customerId ORDER BY createdAt DESC, id DESC")
    fun observeEntries(customerId: Long): kotlinx.coroutines.flow.Flow<List<LedgerEntry>>
    @Query("UPDATE entries SET amount = :amount, note = :note WHERE id = :entryId") suspend fun updateEntry(entryId: Long, amount: Long, note: String)
    @Query("DELETE FROM entries WHERE id = :entryId") suspend fun deleteEntry(entryId: Long)
}

@Database(entities = [Customer::class, LedgerEntry::class], version = 3, exportSchema = false)
abstract class DaftarnaDatabase : RoomDatabase() {
    abstract fun dao(): LedgerDao
    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) { override fun migrate(db: SupportSQLiteDatabase) { db.execSQL("ALTER TABLE customers ADD COLUMN notes TEXT NOT NULL DEFAULT ''") } }
        private val MIGRATION_2_3 = object : Migration(2, 3) { override fun migrate(db: SupportSQLiteDatabase) { db.execSQL("ALTER TABLE customers ADD COLUMN phone TEXT NOT NULL DEFAULT ''") } }
        @Volatile private var INSTANCE: DaftarnaDatabase? = null
        fun get(context: android.content.Context): DaftarnaDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(context.applicationContext, DaftarnaDatabase::class.java, "daftarna.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3).build().also { INSTANCE = it }
        }
    }
}

private val iqLocale = Locale("ar", "IQ")
private fun money(v: Long) = NumberFormat.getIntegerInstance(iqLocale).format(v) + " د.ع"
private fun whatsappPhone(raw: String): String = raw.filter(Char::isDigit).let { digits -> when {
    digits.startsWith("964") -> digits
    digits.startsWith("0") -> "964" + digits.drop(1)
    else -> digits
} }
private fun openWhatsApp(context: Context, rawPhone: String, message: String): Boolean {
    val phone = whatsappPhone(rawPhone)
    if (phone.length < 10) return false
    val prefs = context.getSharedPreferences("whatsapp_auto", Context.MODE_PRIVATE)
    val marker = when {
        message.contains("إجمالي دينك الحالي") -> "إجمالي دينك الحالي"
        message.contains("نؤكد استلام دفعة") -> "نؤكد استلام دفعة"
        message.contains("نذكّرك بوجود دين مستحق") -> "نذكّرك بوجود دين مستحق"
        else -> "يرجى الاحتفاظ بهذه الرسالة"
    }
    prefs.edit().putString("pending_message_marker", marker).putBoolean("pending_send", true).apply()
    val uri = Uri.parse("https://wa.me/$phone?text=" + Uri.encode(message))
    return try { context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (_: Exception) {
        prefs.edit().putBoolean("pending_send", false).apply()
        false
    }
}
private fun dateTime(v: Long): String {
    val f = SimpleDateFormat("yyyy/MM/dd - hh:mm a", iqLocale)
    f.timeZone = TimeZone.getTimeZone("Asia/Baghdad")
    return f.format(Date(v))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DaftarnaApp(db: DaftarnaDatabase) {
    val dao = db.dao()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val customers by dao.observeCustomers().collectAsState(initial = emptyList())
    var screen by remember { mutableStateOf("list") }
    var selectedId by remember { mutableLongStateOf(0L) }
    var search by remember { mutableStateOf("") }
    val searchFocusRequester = remember { FocusRequester() }
    var name by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var goods by remember { mutableStateOf("") }
    var pay by remember { mutableStateOf("") }
    var payDialog by remember { mutableStateOf(false) }
    var returnToDetail by remember { mutableStateOf(false) }
    var detailSection by remember { mutableStateOf("debts") }
    var customerNotes by remember { mutableStateOf("") }
    var editCustomerDialog by remember { mutableStateOf(false) }
    var deleteCustomerDialog by remember { mutableStateOf(false) }
    var editingCustomerId by remember { mutableLongStateOf(0L) }
    var editingName by remember { mutableStateOf("") }
    var editingPhone by remember { mutableStateOf("") }
    var customerMenuId by remember { mutableLongStateOf(0L) }
    var customerMenuExpanded by remember { mutableStateOf(false) }
    var editEntryDialog by remember { mutableStateOf(false) }
    var deleteEntryDialog by remember { mutableStateOf(false) }
    var editingEntryId by remember { mutableLongStateOf(0L) }
    var editingEntryAmount by remember { mutableStateOf("") }
    var editingEntryNote by remember { mutableStateOf("") }
    var editingEntryType by remember { mutableStateOf("DEBT") }
    var error by remember { mutableStateOf("") }
    var voiceTarget by remember { mutableStateOf("command") }
    var pendingVoice by remember { mutableStateOf(false) }
    val speechLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        pendingVoice = false
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty().trim()
            if (spoken.isNotBlank()) {
                when (voiceTarget) {
                    "search" -> search = spoken
                    "name" -> { name = spoken; phone = customers.firstOrNull { it.name.equals(spoken, true) }?.phone.orEmpty() }
                    "goods" -> goods = listOf(goods.trim(), spoken).filter { it.isNotBlank() }.joinToString("، ")
                    "notes" -> customerNotes = listOf(customerNotes.trim(), spoken).filter { it.isNotBlank() }.joinToString(" ")
                    "command" -> {
                        val normalized = spoken.trim()
                        val target = customers.firstOrNull { normalized.contains(it.name, ignoreCase = true) }
                        when {
                            normalized.contains("ابحث") || normalized.contains("دور") || normalized.contains("بحث") -> { search = target?.name ?: normalized.substringAfter("عن", normalized).trim() ; screen = "list" }
                            normalized.contains("أضف") || normalized.contains("اضف") || normalized.contains("دين") || normalized.contains("سجل") -> {
                                if (target != null) { selectedId = target.id; name = target.name; phone = target.phone; returnToDetail = true }
                                else { name = ""; phone = ""; returnToDetail = false }
                                amount = ""; goods = ""; screen = "new"
                            }
                            normalized.contains("حساب") || normalized.contains("اعرض") || normalized.contains("افتح") -> {
                                if (target != null) { selectedId = target.id; screen = "detail" }
                                else android.widget.Toast.makeText(context, "ما لكيت اسم الزبون بالكلام. جرّب تذكر اسمه بوضوح.", android.widget.Toast.LENGTH_LONG).show()
                            }
                            normalized.contains("الرئيسية") || normalized.contains("القائمة") -> screen = "list"
                            else -> android.widget.Toast.makeText(context, "ما فهمت الأمر. جرّب: ابحث عن محمد، أو أضف دين على محمد، أو اعرض حساب محمد.", android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-IQ")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-IQ")
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                putExtra(RecognizerIntent.EXTRA_PROMPT, "تحدث الآن باللهجة العراقية أو العربية")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            try { pendingVoice = true; speechLauncher.launch(intent) }
            catch (_: Exception) { pendingVoice = false; android.widget.Toast.makeText(context, "خدمة التعرف على الصوت غير متوفرة بهذا الجهاز.", android.widget.Toast.LENGTH_LONG).show() }
        } else android.widget.Toast.makeText(context, "فعّل صلاحية الميكروفون حتى تستخدم الأوامر الصوتية.", android.widget.Toast.LENGTH_LONG).show()
    }
    fun startVoice(target: String) {
        voiceTarget = target
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-IQ")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-IQ")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "تحدث الآن")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            try { pendingVoice = true; speechLauncher.launch(intent) }
            catch (_: Exception) { pendingVoice = false; android.widget.Toast.makeText(context, "خدمة التعرف على الصوت غير متوفرة بهذا الجهاز.", android.widget.Toast.LENGTH_LONG).show() }
        } else permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    val selected = customers.firstOrNull { it.id == selectedId }
    val entriesFlow = remember(selectedId) { if (selectedId > 0) dao.observeEntries(selectedId) else kotlinx.coroutines.flow.flowOf(emptyList()) }
    val entries by entriesFlow.collectAsState(initial = emptyList())
    val filtered = customers.filter { it.name.contains(search.trim(), ignoreCase = true) }

    BackHandler(enabled = screen != "list" || payDialog) {
        if (payDialog) payDialog = false
        else screen = if (screen == "new" && returnToDetail) "detail" else "list"
    }

    MaterialTheme(colorScheme = lightColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF176B55), background = androidx.compose.ui.graphics.Color(0xFFF5F7F5))) {
        Scaffold(
            topBar = {
                CenterAlignedTopAppBar(
                    title = { Text(if (screen == "new") "تسجيل دين جديد" else if (screen == "detail") "حساب الزبون" else "دفترنا", fontWeight = FontWeight.Bold) },
                    navigationIcon = { if (screen != "list") IconButton(onClick = { screen = if (screen == "new" && returnToDetail) "detail" else "list" }) { Icon(Icons.Default.ArrowBack, contentDescription = "رجوع") } }
                )
            },
            floatingActionButton = { if (screen == "list") FloatingActionButton(onClick = { name = ""; phone = ""; amount = ""; goods = ""; error = ""; returnToDetail = false; screen = "new" }) { Icon(Icons.Default.Add, contentDescription = "إضافة دين") } }
        ) { pad ->
            when (screen) {
                "list" -> Column(Modifier.fillMaxSize().padding(pad).padding(16.dp)) {
                    Text("حسابات زبائنك", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text("سجّل الديون والدفعات، وكل شيء محفوظ على جهازك.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text("دفترنا مجاني حالياً – نسخة تجريبية", fontWeight = FontWeight.Bold)
                            Text("نقدم لك جميع مميزات التطبيق مجاناً خلال الفترة التجريبية. قد تُطرح مستقبلاً باقات مدفوعة واشتراكات لبعض الخدمات، وسيتم إعلامك مسبقاً قبل تطبيق أي رسوم. شكراً لثقتك بنا ومساعدتنا على تطوير دفترنا.")
                        }
                    }
                    TextButton(onClick = { context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) { Text("إعدادات تفعيل الإرسال التلقائي لواتساب") }
                    Spacer(Modifier.height(10.dp))
                    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("ملخص المحل", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                            Text("إجمالي الديون المستحقة", color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.bodyMedium)
                            Text(money(customers.sumOf { it.balance }), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { searchFocusRequester.requestFocus() }, modifier = Modifier.weight(1f)) {
                                    Icon(Icons.Default.Search, contentDescription = null)
                                    Spacer(Modifier.width(5.dp))
                                    Text("بحث عن زبون")
                                }
                                Button(onClick = { name = ""; phone = ""; amount = ""; goods = ""; error = ""; returnToDetail = false; screen = "new" }, modifier = Modifier.weight(1f)) {
                                    Icon(Icons.Default.Add, contentDescription = null)
                                    Spacer(Modifier.width(5.dp))
                                    Text("إضافة معاملة")
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(search, { search = it }, Modifier.weight(1f).focusRequester(searchFocusRequester), singleLine = true, placeholder = { Text("ابحث عن اسم الزبون…") }, leadingIcon = { Icon(Icons.Default.Search, null) }, shape = RoundedCornerShape(14.dp))
                        IconButton(onClick = { startVoice("search") }) { Icon(Icons.Default.Mic, contentDescription = "البحث بالصوت") }
                        IconButton(onClick = { startVoice("command") }) { Icon(Icons.Default.RecordVoiceOver, contentDescription = "أوامر صوتية") }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("الزبائن (" + customers.size + ")", fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    if (filtered.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(if (customers.isEmpty()) "ماكو زبائن بعد. اضغط + لتسجيل أول دين." else "ماكو اسم مطابق للبحث.") }
                    else LazyColumn(verticalArrangement = Arrangement.spacedBy(9.dp), contentPadding = PaddingValues(bottom = 90.dp)) {
                        items(filtered, key = { it.id }) { c ->
                            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(15.dp)) {
                                Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f).clickable { selectedId = c.id; screen = "detail" }.padding(vertical = 7.dp)) {
                                        Text(c.name, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                                        Text(if (c.balance > 0) "عليه دين" else "حسابه مصفّى", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        if (c.phone.isNotBlank()) Text(c.phone, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text(money(c.balance), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                    Box {
                                        IconButton(onClick = { customerMenuId = c.id; customerMenuExpanded = true }) {
                                            Text("⋮", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                        }
                                        DropdownMenu(expanded = customerMenuExpanded && customerMenuId == c.id, onDismissRequest = { customerMenuExpanded = false }) {
                                            DropdownMenuItem(text = { Text("تعديل بيانات الزبون") }, onClick = {
                                                customerMenuExpanded = false
                                                editingCustomerId = c.id; editingName = c.name; editingPhone = c.phone
                                                editCustomerDialog = true
                                            })
                                            DropdownMenuItem(text = { Text("حذف الزبون", color = MaterialTheme.colorScheme.error) }, onClick = {
                                                customerMenuExpanded = false
                                                editingCustomerId = c.id; editingName = c.name
                                                deleteCustomerDialog = true
                                            })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                "new" -> Column(Modifier.fillMaxSize().padding(pad).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("اكتب اسم الزبون والمبلغ. التاريخ والوقت ينحفظن تلقائياً.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(name, { value -> name = value; phone = customers.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }?.phone.orEmpty(); error = "" }, Modifier.weight(1f), label = { Text("اسم الزبون *") }, placeholder = { Text("مثلاً: محمد أو أبو علي") }, singleLine = true)
                        IconButton(onClick = { startVoice("name") }) { Icon(Icons.Default.Mic, contentDescription = "إدخال الاسم بالصوت") }
                    }
                    customers.filter { name.isNotBlank() && it.name.contains(name, true) }.take(4).forEach { c -> TextButton(onClick = { name = c.name; phone = c.phone }) { Text("اختيار: " + c.name) } }
                    OutlinedTextField(phone, { phone = it.filter { ch -> ch.isDigit() || ch == '+' || ch == ' ' }; error = "" }, Modifier.fillMaxWidth(), label = { Text("رقم واتساب الزبون (اختياري)") }, placeholder = { Text("07xxxxxxxxx") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
                    OutlinedTextField(amount, { amount = it.filter(Char::isDigit); error = "" }, Modifier.fillMaxWidth(), label = { Text("المبلغ بالدينار العراقي *") }, placeholder = { Text("مثلاً: 5000") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(goods, { goods = it }, Modifier.weight(1f), label = { Text("الأغراض (اختياري)") }, placeholder = { Text("حليب، شاي، سكر…") }, minLines = 2)
                        IconButton(onClick = { startVoice("goods") }) { Icon(Icons.Default.Mic, contentDescription = "وصف المشتريات بالصوت") }
                    }
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.weight(1f))
                    Button(onClick = {
                        val n = name.trim(); val a = amount.toLongOrNull()
                        if (n.isBlank()) error = "اكتب اسم الزبون."
                        else if (a == null || a <= 0) error = "اكتب مبلغاً صحيحاً أكبر من صفر."
                        else scope.launch {
                            val existing = dao.findByName(n)
                            val id = existing?.id ?: dao.insertCustomer(Customer(name = n, phone = phone.trim()))
                            if (existing != null && phone.isNotBlank()) dao.updateCustomerPhone(id, phone.trim())
                            dao.insertEntry(LedgerEntry(customerId = id, amount = a, type = "DEBT", note = goods.trim()))
                            val oldBalance = existing?.let { customers.firstOrNull { c -> c.id == it.id }?.balance ?: 0L } ?: 0L
                            val newBalance = oldBalance + a
                            val debtMessage = "عزيزي ${n}، تم تسجيل مشتريات جديدة على حسابك.\n\nتفاصيل المشتريات: ${if (goods.isBlank()) "لم تُسجل تفاصيل الأصناف" else goods.trim()}\nقيمة المشتريات الجديدة: ${money(a)}\nدينك السابق: ${money(oldBalance)}\nإجمالي دينك الحالي: ${money(newBalance)}\nالتاريخ والوقت: ${dateTime(System.currentTimeMillis())}\n\nيرجى الاحتفاظ بهذه الرسالة ومراجعة الحساب إذا لاحظت أي اختلاف. شكراً لثقتك بنا."
                            if (phone.isNotBlank() || existing?.phone?.isNotBlank() == true) {
                                val targetPhone = phone.ifBlank { existing?.phone.orEmpty() }
                                openWhatsApp(context, targetPhone, debtMessage)
                            }
                            selectedId = id; returnToDetail = true; detailSection = "debts"; screen = "detail"
                        }
                    }, Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(14.dp)) { Text("حفظ الدين", style = MaterialTheme.typography.titleMedium) }
                }
                else -> {
                    if (selected == null) Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) { Text("الزبون غير موجود") }
                    else Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp)) {
                        Spacer(Modifier.height(8.dp))
                        Card(shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                                Text(selected.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                Text("مجموع الدين الحالي")
                                Text(money(selected.balance), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(onClick = { name = selected.name; phone = selected.phone; amount = ""; goods = ""; error = ""; returnToDetail = true; screen = "new" }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(13.dp)) { Text("+ إضافة دين") }
                            OutlinedButton(onClick = { pay = ""; error = ""; payDialog = true }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(13.dp)) { Text("تسجيل دفعة") }
                            OutlinedButton(onClick = {
                                if (selected.balance <= 0L) {
                                    android.widget.Toast.makeText(context, "حساب هذا الزبون مُصفّى، لا يوجد مبلغ مستحق للتذكير.", android.widget.Toast.LENGTH_LONG).show()
                                } else if (selected.phone.isBlank()) {
                                    android.widget.Toast.makeText(context, "أضف رقم واتساب للزبون أولاً من شاشة إضافة دين.", android.widget.Toast.LENGTH_LONG).show()
                                } else {
                                    val debtTotal = entries.filter { it.type == "DEBT" }.sumOf { it.amount }
                                    val paidTotal = entries.filter { it.type == "PAYMENT" }.sumOf { it.amount }
                                    val message = "عزيزي ${selected.name}، نذكّرك بوجود مبلغ متبقٍ بذمتك لدى المحل، ونرجو منك تسديده.\n\nمجموع الدين: ${money(debtTotal)}\nمجموع الواصل: ${money(paidTotal)}\nالمبلغ المتبقي المطلوب تسديده: ${money(selected.balance)}\nتاريخ التذكير: ${dateTime(System.currentTimeMillis())}\n\nنشكرك على تعاونك وثقتك بنا."
                                    openWhatsApp(context, selected.phone, message)
                                }
                            }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(13.dp)) { Text("تذكير واتساب") }
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("debts" to "الديون", "payments" to "الدفعات", "statement" to "كشف الحساب", "notes" to "الملاحظات").forEach { (key, label) ->
                                FilterChip(selected = detailSection == key, onClick = { detailSection = key }, label = { Text(label) })
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        when (detailSection) {
                            "statement" -> {
                                val chronological = entries.sortedWith(compareBy<LedgerEntry> { it.createdAt }.thenBy { it.id })
                                var runningBalance = 0L
                                val statementRows = chronological.map { entry ->
                                    runningBalance += if (entry.type == "DEBT") entry.amount else -entry.amount
                                    entry to runningBalance
                                }.asReversed()
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("كشف الحساب", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                                    Text("الرصيد: " + money(selected.balance), color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                }
                                Spacer(Modifier.height(6.dp))
                                OutlinedButton(onClick = {
                                    if (selected.phone.isBlank()) android.widget.Toast.makeText(context, "أضف رقم واتساب للزبون أولاً.", android.widget.Toast.LENGTH_LONG).show()
                                    else {
                                        val lines = chronological.mapIndexed { index, item ->
                                            val prior = chronological.take(index + 1).sumOf { if (it.type == "DEBT") it.amount else -it.amount }
                                            "${dateTime(item.createdAt)} | ${if (item.type == "DEBT") "دين +" else "دفعة −"} | ${money(item.amount)} | ملاحظة: ${item.note.ifBlank { "—" }} | الباقي: ${money(prior)}"
                                        }
                                        val message = "كشف حساب الزبون: ${selected.name}\n\n" + lines.joinToString("\n") + "\n\nالرصيد الحالي: ${money(selected.balance)}\n\nشكراً لتعاملكم معنا."
                                        openWhatsApp(context, selected.phone, message)
                                    }
                                }, modifier = Modifier.fillMaxWidth()) { Text("إرسال الكشف بالواتساب") }
                                Spacer(Modifier.height(6.dp))
                                if (statementRows.isEmpty()) Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { Text("لا توجد حركات مسجلة لهذا الزبون.") }
                                else LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 12.dp)) {
                                    items(statementRows, key = { it.first.id }) { (entry, balanceAfter) ->
                                        val isDebt = entry.type == "DEBT"
                                        Card(shape = RoundedCornerShape(13.dp)) {
                                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                                    Text(if (isDebt) "دين  +" else "دفعة  −", color = if (isDebt) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color(0xFF16834A), fontWeight = FontWeight.Bold)
                                                    Text((if (isDebt) "+" else "−") + money(entry.amount), color = if (isDebt) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color(0xFF16834A), fontWeight = FontWeight.Bold)
                                                }
                                                Text("التاريخ والوقت: " + dateTime(entry.createdAt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                Text("النوع: " + if (isDebt) "دين" else "دفعة", style = MaterialTheme.typography.bodySmall)
                                                Text("الملاحظة: " + entry.note.ifBlank { "—" }, style = MaterialTheme.typography.bodySmall)
                                                Text("الباقي بعد الحركة: " + money(balanceAfter), fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                                    TextButton(onClick = { editingEntryId = entry.id; editingEntryAmount = entry.amount.toString(); editingEntryNote = entry.note; editingEntryType = entry.type; editEntryDialog = true }) { Text("تعديل") }
                                                    TextButton(onClick = { editingEntryId = entry.id; deleteEntryDialog = true }) { Text("حذف", color = MaterialTheme.colorScheme.error) }
                                                }
                                            }
                                        }
                                    }
                                }
                                if (statementRows.isNotEmpty() && statementRows.first().second != selected.balance) {
                                    Text("تنبيه: يوجد اختلاف بين مجموع الحركات والرصيد الحالي. راجع سجل الحركات.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            "notes" -> {
                                LaunchedEffect(selected.id, selected.notes) { customerNotes = selected.notes }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedTextField(value = customerNotes, onValueChange = { customerNotes = it }, modifier = Modifier.weight(1f), label = { Text("ملاحظات عن الزبون") }, placeholder = { Text("اكتب ملاحظاتك هنا…") }, minLines = 5)
                                    IconButton(onClick = { startVoice("notes") }) { Icon(Icons.Default.Mic, contentDescription = "إملاء الملاحظات بالصوت") }
                                }
                                Button(onClick = { scope.launch { dao.updateCustomerNotes(selected.id, customerNotes) } }, modifier = Modifier.fillMaxWidth()) { Text("حفظ الملاحظات") }
                            }
                            else -> {
                                val shownEntries = entries.filter { if (detailSection == "debts") it.type == "DEBT" else it.type == "PAYMENT" }
                                    .sortedWith(compareByDescending<LedgerEntry> { it.createdAt }.thenByDescending { it.id })
                                Text(if (detailSection == "debts") "سجل الديون" else "سجل الدفعات", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(6.dp))
                                if (shownEntries.isEmpty()) Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { Text(if (detailSection == "debts") "لا توجد ديون مسجلة." else "لا توجد دفعات مسجلة.") }
                                else LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(shownEntries, key = { it.id }) { e ->
                                        Card(shape = RoundedCornerShape(13.dp)) {
                                            Row(Modifier.fillMaxWidth().padding(13.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(if (e.type == "DEBT") "دين" else "دفعة مستلمة", fontWeight = FontWeight.Bold)
                                                    Text("التاريخ والوقت: " + dateTime(e.createdAt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    if (e.note.isNotBlank()) Text("ملاحظة: " + e.note)
                                                }
                                                Text((if (e.type == "DEBT") "+" else "−") + money(e.amount), color = if (e.type == "DEBT") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (editCustomerDialog) AlertDialog(
            onDismissRequest = { editCustomerDialog = false },
            title = { Text("تعديل بيانات الزبون") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = editingName, onValueChange = { editingName = it }, label = { Text("اسم الزبون") }, singleLine = true)
                    OutlinedTextField(value = editingPhone, onValueChange = { editingPhone = it.filter { ch -> ch.isDigit() || ch == '+' || ch == ' ' } }, label = { Text("رقم الهاتف / واتساب") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
                }
            },
            confirmButton = { TextButton(onClick = {
                val cleanName = editingName.trim()
                if (cleanName.isBlank()) {
                    android.widget.Toast.makeText(context, "اسم الزبون لا يمكن أن يكون فارغاً.", android.widget.Toast.LENGTH_LONG).show()
                } else scope.launch {
                    try {
                        dao.updateCustomer(cleanName, editingPhone.trim(), editingCustomerId)
                        if (selectedId == editingCustomerId) { name = cleanName; phone = editingPhone.trim() }
                        editCustomerDialog = false
                    } catch (_: Exception) {
                        android.widget.Toast.makeText(context, "يوجد زبون آخر مسجل بالاسم نفسه.", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }) { Text("حفظ التعديل") } },
            dismissButton = { TextButton(onClick = { editCustomerDialog = false }) { Text("إلغاء") } }
        )
        if (deleteCustomerDialog) AlertDialog(
            onDismissRequest = { deleteCustomerDialog = false },
            title = { Text("حذف الزبون") },
            text = { Text("هل تريد حذف «$editingName»؟ سيتم حذف سجل ديونه ودفعاته المرتبط بهذا الحساب نهائياً.") },
            confirmButton = { TextButton(onClick = {
                scope.launch {
                    dao.deleteCustomer(editingCustomerId)
                    if (selectedId == editingCustomerId) { selectedId = 0L; screen = "list" }
                    deleteCustomerDialog = false
                }
            }) { Text("حذف", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { deleteCustomerDialog = false }) { Text("إلغاء") } }
        )
        if (editEntryDialog) AlertDialog(
            onDismissRequest = { editEntryDialog = false },
            title = { Text(if (editingEntryType == "DEBT") "تعديل حركة دين" else "تعديل حركة دفعة") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = editingEntryAmount, onValueChange = { editingEntryAmount = it.filter(Char::isDigit) }, label = { Text("المبلغ بالدينار") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(value = editingEntryNote, onValueChange = { editingEntryNote = it }, label = { Text("الملاحظة") }, minLines = 2)
                }
            },
            confirmButton = { TextButton(onClick = {
                val editedAmount = editingEntryAmount.toLongOrNull()
                if (editedAmount == null || editedAmount <= 0L) android.widget.Toast.makeText(context, "أدخل مبلغاً صحيحاً أكبر من صفر.", android.widget.Toast.LENGTH_LONG).show()
                else scope.launch { dao.updateEntry(editingEntryId, editedAmount, editingEntryNote.trim()); editEntryDialog = false }
            }) { Text("حفظ") } },
            dismissButton = { TextButton(onClick = { editEntryDialog = false }) { Text("إلغاء") } }
        )
        if (deleteEntryDialog) AlertDialog(
            onDismissRequest = { deleteEntryDialog = false },
            title = { Text("حذف الحركة") },
            text = { Text("هل تريد حذف هذه الحركة نهائياً؟ سيتم تحديث كشف الحساب والرصيد تلقائياً.") },
            confirmButton = { TextButton(onClick = { scope.launch { dao.deleteEntry(editingEntryId); deleteEntryDialog = false } }) { Text("حذف", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { deleteEntryDialog = false }) { Text("إلغاء") } }
        )
        if (payDialog && selected != null) AlertDialog(
            onDismissRequest = { payDialog = false },
            title = { Text("تسجيل دفعة من " + selected.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("الدين الحالي: " + money(selected.balance))
                    OutlinedTextField(pay, { pay = it.filter(Char::isDigit); error = "" }, label = { Text("المبلغ المستلم بالدينار") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = { TextButton(onClick = {
                val a = pay.toLongOrNull()
                when {
                    a == null || a <= 0 -> error = "أدخل مبلغاً صحيحاً."
                    a > selected.balance -> error = "الدفعة أكبر من الدين الحالي."
                    else -> scope.launch {
                        val paymentTime = System.currentTimeMillis()
                        dao.insertEntry(LedgerEntry(customerId = selected.id, amount = a, type = "PAYMENT", createdAt = paymentTime))
                        payDialog = false
                        val updatedPaid = entries.filter { it.type == "PAYMENT" }.sumOf { it.amount } + a
                        val updatedBalance = (selected.balance - a).coerceAtLeast(0L)
                        val totalDebt = updatedPaid + updatedBalance
                        val message = "عزيزي ${selected.name}، نؤكد استلام دفعة من حسابك لدى المحل.\n\nمجموع الدين: ${money(totalDebt)}\nمجموع الواصل: ${money(updatedPaid)}\nالمتبقي عليك: ${money(updatedBalance)}\nتاريخ ووقت استلام الدفعة: ${dateTime(paymentTime)}\n\nيرجى الاحتفاظ بهذه الرسالة لمراجعة الحساب عند الحاجة. شكراً لثقتك بنا."
                        if (selected.phone.isNotBlank()) openWhatsApp(context, selected.phone, message)
                    }
                }
            }) { Text("تأكيد الدفعة") } },
            dismissButton = { TextButton(onClick = { payDialog = false }) { Text("إلغاء") } }
        )
    }
}
