package com.lighttv.launcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
class FileAdapter(private var items:List<FileItem>,private val click:(FileItem)->Unit,private val longClick:(FileItem)->Unit):RecyclerView.Adapter<FileAdapter.Holder>(){
 class Holder(v:View):RecyclerView.ViewHolder(v){val icon:ImageView=v.findViewById(R.id.ivFileIcon);val name:TextView=v.findViewById(R.id.tvFileName);val meta:TextView=v.findViewById(R.id.tvFileMeta);val hint:TextView=v.findViewById(R.id.tvFileActionHint)}
 override fun onCreateViewHolder(p:ViewGroup,t:Int)=Holder(LayoutInflater.from(p.context).inflate(R.layout.item_file_entry,p,false))
 override fun onBindViewHolder(h:Holder,pos:Int){val f=items[pos];h.name.text=f.displayName;h.meta.text=f.metaText;h.icon.setImageResource(if(f.isDirectory)R.drawable.ic_ios_folder else R.drawable.ic_ios_file);h.hint.text=if(f.isDirectory)"Открыть ▸" else if(f.file.extension.equals("apk",true))"APK" else "Открыть";h.itemView.setOnClickListener{click(f)};h.itemView.setOnLongClickListener{longClick(f);true}}
 override fun getItemCount()=items.size
 fun updateFiles(v:List<FileItem>){items=v;notifyDataSetChanged()}
}
