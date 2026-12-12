package com.lighttv.launcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
class AppAdapter(private var items:List<AppInfo>,private val onAppClick:(AppInfo)->Unit):RecyclerView.Adapter<AppAdapter.Holder>(){
 class Holder(v:View):RecyclerView.ViewHolder(v){val icon:ImageView=v.findViewById(R.id.ivAppIcon);val name:TextView=v.findViewById(R.id.tvAppName)}
 override fun onCreateViewHolder(p:ViewGroup,t:Int)=Holder(LayoutInflater.from(p.context).inflate(R.layout.item_app_tile,p,false))
 override fun onBindViewHolder(h:Holder,pos:Int){val a=items[pos];h.name.text=a.label;h.icon.setImageDrawable(a.icon);h.itemView.setOnFocusChangeListener{v,f->val s=if(f)1.06f else 1f;v.animate().scaleX(s).scaleY(s).setDuration(120).start()};h.itemView.setOnClickListener{onAppClick(a)}}
 override fun getItemCount()=items.size
 fun updateList(v:List<AppInfo>){items=v;notifyDataSetChanged()}
}
