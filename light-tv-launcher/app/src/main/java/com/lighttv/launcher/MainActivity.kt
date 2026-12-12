package com.lighttv.launcher

import android.Manifest
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.Locale

class MainActivity:AppCompatActivity(){
 private lateinit var apps:List<AppInfo>;private lateinit var mainAdapter:AppAdapter;private lateinit var libAdapter:AppAdapter;private lateinit var files:FileAdapter
 private lateinit var explorer:View;private lateinit var library:View;private lateinit var control:View
 private lateinit var island:TextView;private lateinit var ram:TextView;private lateinit var storage:TextView
 private lateinit var path:TextView;private lateinit var empty:TextView;private lateinit var storageInfo:TextView;private lateinit var grant:View
 private var dir=Environment.getExternalStorageDirectory()
 override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);setContentView(R.layout.activity_main)
 explorer=findViewById(R.id.overlayFileExplorer);library=findViewById(R.id.overlayAppLibrary);control=findViewById(R.id.overlayControlCenter)
 island=findViewById(R.id.tvIslandStatus);ram=findViewById(R.id.tvRamWidgetSub);storage=findViewById(R.id.tvStorageWidgetSub)
 apps=loadApps();val main=findViewById<RecyclerView>(R.id.rvMainApps);main.layoutManager=LinearLayoutManager(this,LinearLayoutManager.HORIZONTAL,false);mainAdapter=AppAdapter(apps){launch(it)};main.adapter=mainAdapter
 setupLibrary();setupExplorer();setupButtons();setupControl();stats()
 }
 private fun loadApps():List<AppInfo>{val m=LinkedHashMap<String,AppInfo>();val pm=packageManager
 listOf(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)).forEach{q->pm.queryIntentActivities(q,PackageManager.MATCH_ALL).forEach{r->val p=r.activityInfo.packageName;if(p!=packageName&&!m.containsKey(p))m[p]=AppInfo(r.loadLabel(pm).toString(),p,r.loadIcon(pm))}}
 return m.values.sortedBy{it.label.lowercase(Locale.ROOT)}}
 private fun launch(a:AppInfo){val i=packageManager.getLeanbackLaunchIntentForPackage(a.packageName)?:packageManager.getLaunchIntentForPackage(a.packageName);if(i!=null)startActivity(i)else toast("Не удалось открыть ${a.label}")}
 private fun setupLibrary(){val rv=findViewById<RecyclerView>(R.id.rvAllAppsGrid);rv.layoutManager=GridLayoutManager(this,6);libAdapter=AppAdapter(apps){library.visibility=View.GONE;launch(it)};rv.adapter=libAdapter
 findViewById<EditText>(R.id.etLibrarySearch).addTextChangedListener(object:TextWatcher{override fun beforeTextChanged(s:CharSequence?,st:Int,c:Int,a:Int){};override fun onTextChanged(s:CharSequence?,st:Int,b:Int,c:Int){val q=s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty();libAdapter.updateList(if(q.isEmpty())apps else apps.filter{it.label.lowercase(Locale.ROOT).contains(q)})};override fun afterTextChanged(s:Editable?) {}})
 findViewById<View>(R.id.btnCloseLibrary).setOnClickListener{library.visibility=View.GONE}}
 private fun setupExplorer(){path=findViewById(R.id.tvFeCurrentPath);empty=findViewById(R.id.tvFeEmptyHint);storageInfo=findViewById(R.id.tvFeStorageInfo);grant=findViewById(R.id.btnFeGrantPerm)
 val rv=findViewById<RecyclerView>(R.id.rvFileList);rv.layoutManager=LinearLayoutManager(this);files=FileAdapter(emptyList(),{f->if(f.isDirectory)browse(f.file)else openFile(f.file)},{f->delete(f)});rv.adapter=files
 findViewById<View>(R.id.feNavInternal).setOnClickListener{browse(Environment.getExternalStorageDirectory())};findViewById<View>(R.id.feNavUsb).setOnClickListener{usb()}
 findViewById<View>(R.id.feNavDownloads).setOnClickListener{browse(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))}
 findViewById<View>(R.id.feNavMovies).setOnClickListener{browse(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))}
 findViewById<View>(R.id.btnFeUp).setOnClickListener{dir.parentFile?.let{browse(it)}?:toast("Корневой каталог")}
 grant.setOnClickListener{permission()};findViewById<View>(R.id.btnCloseExplorer).setOnClickListener{explorer.visibility=View.GONE}}
 private fun openExplorer(){explorer.visibility=View.VISIBLE;checkPermission();browse(dir);findViewById<View>(R.id.feNavInternal).requestFocus()}
 private fun checkPermission(){val ok=if(Build.VERSION.SDK_INT>=30)Environment.isExternalStorageManager() else ContextCompat.checkSelfPermission(this,Manifest.permission.READ_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED;grant.visibility=if(ok)View.GONE else View.VISIBLE}
 private fun permission(){if(Build.VERSION.SDK_INT>=30){try{startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,Uri.parse("package:$packageName")))}catch(e:Exception){startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))}}else ActivityCompat.requestPermissions(this,arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE,Manifest.permission.WRITE_EXTERNAL_STORAGE),101)}
 private fun usb(){val ds=File("/storage").listFiles()?.filter{it.isDirectory&&it.name!="emulated"&&it.name!="self"&&it.canRead()}.orEmpty();files.updateFiles(ds.map{FileItem(it,"USB • ${it.name}",true,it.absolutePath)});path.text="/storage";empty.visibility=if(ds.isEmpty())View.VISIBLE else View.GONE;if(ds.isEmpty())toast("USB не обнаружен")}
 private fun browse(d:File){dir=d;path.text=d.absolutePath;val list=d.listFiles()?.filterNot{it.name.startsWith(".")}?.sortedWith(compareBy<File>{!it.isDirectory}.thenBy{it.name.lowercase(Locale.ROOT)}).orEmpty()
 val mapped=list.map{f->FileItem(f,f.name,f.isDirectory,if(f.isDirectory)"Папка • ${f.listFiles()?.size?:0}" else "Файл • ${size(f.length())}")};files.updateFiles(mapped);empty.visibility=if(mapped.isEmpty())View.VISIBLE else View.GONE}
 private fun openFile(f:File){try{val mime=MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase(Locale.ROOT))?:"*/*";startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(f),mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"Открыть с помощью"))}catch(e:Exception){toast("Нет приложения для открытия файла")}}
 private fun delete(f:FileItem){AlertDialog.Builder(this).setTitle("Удалить объект?").setMessage("Удалить «${f.displayName}»?").setPositiveButton("Удалить"){_,_->val ok=if(f.isDirectory)f.file.deleteRecursively()else f.file.delete();if(ok)browse(dir)else toast("Не удалось удалить")}.setNegativeButton("Отмена",null).show()}
 private fun size(n:Long):String=when{n<1024->"$n Б";n<1048576->String.format(Locale.US,"%.1f КБ",n/1024.0);n<1073741824->String.format(Locale.US,"%.1f МБ",n/1048576.0);else->String.format(Locale.US,"%.2f ГБ",n/1073741824.0)}
 private fun stats(){val mi=ActivityManager.MemoryInfo();(getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi);val f=mi.availMem/1048576;val t=mi.totalMem/1048576;island.text="iOS 20 Spatial • ОЗУ: $f МБ";ram.text="Свободно $f / $t МБ"
 try{val s=StatFs(Environment.getExternalStorageDirectory().path);storage.text="Свободно ${size(s.availableBytes)} из ${size(s.totalBytes)}";storageInfo.text=storage.text}catch(e:Exception){}}
 private fun setupControl(){findViewById<View>(R.id.ccBtnWifi).setOnClickListener{startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))};findViewById<View>(R.id.ccBtnBluetooth).setOnClickListener{try{startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))}catch(e:Exception){startActivity(Intent(Settings.ACTION_SETTINGS))}};findViewById<View>(R.id.ccBtnDisplay).setOnClickListener{startActivity(Intent(Settings.ACTION_SETTINGS))};findViewById<View>(R.id.ccBtnClose).setOnClickListener{control.visibility=View.GONE}}
 private fun setupButtons(){findViewById<View>(R.id.btnRemotePill).setOnClickListener{startActivity(Intent(this, RadikControlPairingActivity::class.java))};val openLib={library.visibility=View.VISIBLE;findViewById<View>(R.id.btnCloseLibrary).requestFocus()};findViewById<View>(R.id.btnFilesPill).setOnClickListener{openExplorer()};findViewById<View>(R.id.widgetFilesCard).setOnClickListener{openExplorer()};findViewById<View>(R.id.btnSearchPill).setOnClickListener{openLib()};findViewById<View>(R.id.btnControlCenter).setOnClickListener{control.visibility=View.VISIBLE;findViewById<View>(R.id.ccBtnWifi).requestFocus()};findViewById<View>(R.id.widgetBoostCard).setOnClickListener{System.gc();stats();toast("Память обновлена")}}
 private fun toast(s:String){Toast.makeText(this,s,Toast.LENGTH_SHORT).show()}
 override fun onBackPressed(){when{explorer.visibility==View.VISIBLE->{if(dir!=Environment.getExternalStorageDirectory()&&dir.parentFile!=null)browse(dir.parentFile!!)else explorer.visibility=View.GONE};library.visibility==View.VISIBLE->library.visibility=View.GONE;control.visibility==View.VISIBLE->control.visibility=View.GONE;else->super.onBackPressed()}}
}
