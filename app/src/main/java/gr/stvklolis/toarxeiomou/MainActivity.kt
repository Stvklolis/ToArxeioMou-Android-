package gr.stvklolis.toarxeiomou

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class ArchiveItem(val id:String, var title:String, var fileName:String, var category:String, var folder:String, var favorite:Boolean=false)
data class ArchiveState(val items:MutableList<ArchiveItem> = mutableListOf(), val folders:MutableList<String> = mutableListOf("Προσωπικά","Οικονομικά","Συμβόλαια"), val categories:MutableList<String> = mutableListOf("Ταυτότητα","Συμβόλαια","Λογαριασμοί","Εγγυήσεις","Άλλα"))

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?) { super.onCreate(savedInstanceState); setContent { ArchiveApp(this) } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArchiveApp(context:Context) {
    val prefs = remember { context.getSharedPreferences("archive",Context.MODE_PRIVATE) }
    var unlocked by remember { mutableStateOf(false) }
    var entered by remember { mutableStateOf("") }
    var state by remember { mutableStateOf(loadState(context)) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("Όλα") }
    var themeName by remember { mutableStateOf(prefs.getString("theme","Sky Blue") ?: "Sky Blue") }
    var showSettings by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    var showNewFolder by remember { mutableStateOf(false) }
    var showNewCategory by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Άλλα") }
    var folder by remember { mutableStateOf("Προσωπικά") }
    var newName by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    val tones = linkedMapOf("Sky Blue" to Color(0xFFDCEAF7),"Lavender" to Color(0xFFE7DFF2),"Mint Green" to Color(0xFFDDEDE3),"Peach" to Color(0xFFF6E5D9),"Vanilla" to Color(0xFFF4EBCB),"Rose" to Color(0xFFF1DFE5))
    val accent = tones[themeName] ?: tones.getValue("Sky Blue")
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null && title.isNotBlank()) runCatching {
            val extension = context.contentResolver.getType(uri)?.substringAfter("/") ?: "file"
            val fileName = "document_${System.currentTimeMillis()}.${extension.replace("jpeg","jpg")}"
            val target = File(context.filesDir,"documents").apply{mkdirs()}.resolve(fileName)
            context.contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { input.copyTo(it) } }
            state.items.add(ArchiveItem(UUID.randomUUID().toString(),title.trim(),fileName,category,folder))
            saveState(context,state); state=loadState(context); title=""
            notice="Το έγγραφο αποθηκεύτηκε."
        }.onFailure { notice="Αποτυχία εισαγωγής αρχείου." }
        else if(uri!=null) notice="Συμπλήρωσε τίτλο πριν επιλέξεις αρχείο."
    }
    if(!unlocked) {
        Surface(Modifier.fillMaxSize(),color=accent) {
            Column(Modifier.fillMaxSize().padding(24.dp),verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
                Icon(Icons.Default.FolderCopy,null,tint=Color(0xFF526D86),modifier=Modifier.size(76.dp))
                Text("ΤΟ ΑΡΧΕΙΟ ΜΟΥ",fontSize=26.sp,color=Color(0xFF34516D))
                Spacer(Modifier.height(20.dp))
                Text(if(prefs.contains("pin")) "Εισαγωγή PIN" else "Δημιουργία προσωπικού PIN")
                OutlinedTextField(entered,{entered=it.filter(Char::isDigit).take(8)},label={Text("PIN")})
                Button(onClick={
                    if(!prefs.contains("pin") && entered.length>=4){prefs.edit().putString("pin",entered).apply();unlocked=true;entered=""}
                    else if(entered==prefs.getString("pin","")){unlocked=true;entered=""}
                    else notice="Λανθασμένο PIN. Χρειάζονται τουλάχιστον 4 ψηφία."
                }) { Text(if(prefs.contains("pin")) "Ξεκλείδωμα" else "Αποθήκευση PIN") }
                Text(notice)
            }
        }
        return
    }
    Scaffold(containerColor=Color(0xFFF9FAFC),topBar={TopAppBar(title={Text("ΤΟ ΑΡΧΕΙΟ ΜΟΥ")},actions={IconButton(onClick={showSettings=true}){Icon(Icons.Default.Settings,null)}})},floatingActionButton={FloatingActionButton(onClick={showAdd=true},containerColor=accent){Icon(Icons.Default.Add,null)}}) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().padding(horizontal=16.dp)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                HomeTile("Έγγραφα",Icons.Default.Description,Modifier.weight(1f),accent){filter="Όλα"}
                HomeTile("Αγαπημένα",Icons.Default.Favorite,Modifier.weight(1f),accent){filter="Αγαπημένα"}
                HomeTile("Φάκελοι",Icons.Default.Folder,Modifier.weight(1f),accent){filter="Φάκελοι"}
            }
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(query,{query=it},modifier=Modifier.fillMaxWidth(),placeholder={Text("Αναζήτηση τίτλου εγγράφου…")},leadingIcon={Icon(Icons.Default.Search,null)},singleLine=true)
            Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                TextButton(onClick={filter="Όλα"}){Text("Όλα")}
                TextButton(onClick={filter="Αγαπημένα"}){Text("Αγαπημένα")}
                TextButton(onClick={filter="Φάκελοι"}){Text("Φάκελοι")}
            }
            if(filter=="Φάκελοι") {
                Row(verticalAlignment=Alignment.CenterVertically){Text("Οι φάκελοί μου",style=MaterialTheme.typography.titleMedium);Spacer(Modifier.weight(1f));TextButton(onClick={showNewFolder=true}){Text("Νέος φάκελος")}}
                LazyColumn { items(state.folders){ f -> ListItem(headlineContent={Text(f)},supportingContent={Text("${state.items.count{it.folder==f}} έγγραφα")},leadingContent={Icon(Icons.Default.Folder,null)},modifier=Modifier.clickable{folder=f;filter=f}) } }
            } else {
                Text(if(filter=="Αγαπημένα") "Αγαπημένα έγγραφα" else "Τα έγγραφά μου",style=MaterialTheme.typography.titleMedium)
                val shown=state.items.filter { it.title.contains(query,true) && (filter=="Όλα" || it.favorite || it.folder==filter) }
                LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    items(shown,key={it.id}) { item ->
                        Card(Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(10.dp),verticalAlignment=Alignment.CenterVertically) {
                                Icon(Icons.Default.InsertDriveFile,null,tint=Color(0xFF657D95),modifier=Modifier.size(30.dp))
                                Column(Modifier.weight(1f).padding(start=10.dp)){Text(item.title);Text("${item.category} • ${item.folder}",style=MaterialTheme.typography.bodySmall)}
                                IconButton(onClick={item.favorite=!item.favorite;saveState(context,state);state=loadState(context)}){Icon(if(item.favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,null)}
                                IconButton(onClick={File(context.filesDir,"documents/${item.fileName}").delete();state.items.remove(item);saveState(context,state);state=loadState(context)}){Icon(Icons.Default.Delete,null)}
                            }
                        }
                    }
                }
            }
        }
    }
    if(showAdd) AlertDialog(onDismissRequest={showAdd=false},title={Text("Προσθήκη εγγράφου")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(title,{title=it},label={Text("Τίτλος εγγράφου *")})
            Text("Κατηγορία")
            state.categories.forEach { TextButton(onClick={category=it}){Text(if(category==it) "✓ $it" else it)} }
            Text("Φάκελος")
            state.folders.forEach { TextButton(onClick={folder=it}){Text(if(folder==it) "✓ $it" else it)} }
        }
    },confirmButton={TextButton(onClick={if(title.isNotBlank()){showAdd=false;picker.launch(arrayOf("application/pdf","image/*"))}}){Text("Επιλογή αρχείου")}},dismissButton={TextButton(onClick={showAdd=false}){Text("Άκυρο")}})
    if(showNewFolder) AlertDialog(onDismissRequest={showNewFolder=false},title={Text("Νέος φάκελος")},text={OutlinedTextField(newName,{newName=it},label={Text("Όνομα")})},confirmButton={TextButton(onClick={if(newName.isNotBlank()){state.folders.add(newName.trim());saveState(context,state);state=loadState(context);newName="";showNewFolder=false}}){Text("Δημιουργία")}})
    if(showSettings) AlertDialog(onDismissRequest={showSettings=false},title={Text("Ρυθμίσεις")},text={
        Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text("Επιλογή Pastel θέματος")
            tones.forEach { (name,color) -> TextButton(onClick={themeName=name;prefs.edit().putString("theme",name).apply()}){Text(if(themeName==name) "✓ $name" else name)} }
            TextButton(onClick={exportBackup(context);notice="Το Backup αποθηκεύτηκε στα αρχεία της εφαρμογής."}){Text("Δημιουργία πλήρους Backup")}
            Text("Η επαναφορά Backup και ο συγχρονισμός Wi-Fi θα προστεθούν στην επόμενη υλοποίηση.")
            TextButton(onClick={showSettings=false}){Text("Κλείσιμο")}
        }
    },confirmButton={})
    if(notice.isNotBlank()) LaunchedEffect(notice){kotlinx.coroutines.delay(2500);notice=""}
}

@Composable
fun HomeTile(label:String,icon:androidx.compose.ui.graphics.vector.ImageVector,modifier:Modifier,color:Color,click:()->Unit) {
    Card(modifier.clickable(onClick=click),colors=CardDefaults.cardColors(containerColor=color),shape=RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(12.dp),horizontalAlignment=Alignment.CenterHorizontally){Icon(icon,null,modifier=Modifier.size(28.dp));Text(label,fontSize=12.sp)}
    }
}

fun loadState(context:Context):ArchiveState {
    val raw=context.getSharedPreferences("archive",Context.MODE_PRIVATE).getString("data",null) ?: return ArchiveState()
    return runCatching{Gson().fromJson<ArchiveState>(raw,object:TypeToken<ArchiveState>(){}.type)}.getOrElse{ArchiveState()}
}
fun saveState(context:Context,state:ArchiveState){context.getSharedPreferences("archive",Context.MODE_PRIVATE).edit().putString("data",Gson().toJson(state)).apply()}
fun exportBackup(context:Context) {
    val output=File(context.getExternalFilesDir(null),"ToArxeioMou-Backup.zip")
    ZipOutputStream(FileOutputStream(output)).use { zip ->
        zip.putNextEntry(ZipEntry("archive.json"));zip.write(Gson().toJson(loadState(context)).toByteArray());zip.closeEntry()
        File(context.filesDir,"documents").listFiles()?.forEach { file -> zip.putNextEntry(ZipEntry("documents/${file.name}"));file.inputStream().use{it.copyTo(zip)};zip.closeEntry() }
    }
}
fun importBackup(context:Context) {
    val backup=File(context.getExternalFilesDir(null),"ToArxeioMou-Backup.zip")
    if(!backup.exists())return
    ZipInputStream(FileInputStream(backup)).use { zip ->
        var entry=zip.nextEntry
        while(entry!=null) {
            if(entry.name=="archive.json") context.getSharedPreferences("archive",Context.MODE_PRIVATE).edit().putString("data",zip.readBytes().toString(Charsets.UTF_8)).apply()
            else if(entry.name.startsWith("documents/") && !entry.name.contains("..")) {val target=File(context.filesDir,entry.name);target.parentFile?.mkdirs();target.outputStream().use{zip.copyTo(it)}}
            zip.closeEntry();entry=zip.nextEntry
        }
    }
}
