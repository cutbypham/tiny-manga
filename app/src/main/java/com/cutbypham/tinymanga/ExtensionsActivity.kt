package com.cutbypham.tinymanga

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class ExtensionsActivity : AppCompatActivity() {

    private lateinit var rvExtensions: RecyclerView
    private lateinit var tvEmptyExtensions: TextView
    private lateinit var adapter: ExtAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_extensions)

        rvExtensions = findViewById(R.id.rvExtensions)
        tvEmptyExtensions = findViewById(R.id.tvEmptyExtensions)

        adapter = ExtAdapter()
        rvExtensions.layoutManager = LinearLayoutManager(this)
        rvExtensions.adapter = adapter

        findViewById<Button>(R.id.btnOpenWebView).setOnClickListener {
            startActivity(Intent(this, WebViewActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        val list = ExtensionHost.listInstalled(this)
        adapter.submit(list)
        tvEmptyExtensions.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    private class ExtAdapter : RecyclerView.Adapter<ExtAdapter.VH>() {
        private var items: List<InstalledExtension> = emptyList()

        fun submit(newItems: List<InstalledExtension>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_extension, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val nsfwTag = if (item.isNsfw) " · 18+" else ""
            holder.name.text = "${item.name} v${item.versionName}$nsfwTag"
            holder.meta.text = "${item.pkgName}\n${item.status}"
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.tvExtName)
            val meta: TextView = view.findViewById(R.id.tvExtMeta)
        }
    }
}
