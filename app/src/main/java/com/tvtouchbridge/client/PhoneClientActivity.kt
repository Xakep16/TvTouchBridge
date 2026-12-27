package com.tvtouchbridge.client

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tvtouchbridge.MainActivity
import com.tvtouchbridge.TvTouchApp
import com.tvtouchbridge.databinding.ActivityPhoneClientBinding
import com.tvtouchbridge.databinding.ItemDiscoveredTvBinding
import com.tvtouchbridge.network.DiscoveredTv
import com.tvtouchbridge.network.NsdHelper
import com.tvtouchbridge.protocol.Protocol

class PhoneClientActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPhoneClientBinding
    private lateinit var nsdHelper: NsdHelper
    private val adapter = DiscoveredTvAdapter { tv ->
        connectTo(tv.host, tv.port)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPhoneClientBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val baseL = binding.root.paddingLeft
        val baseT = binding.root.paddingTop
        val baseR = binding.root.paddingRight
        val baseB = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(baseL + bars.left, baseT + bars.top, baseR + bars.right, baseB + bars.bottom)
            insets
        }

        val prefs = TvTouchApp.prefs(this)
        binding.etIp.setText(prefs.getString(TvTouchApp.KEY_LAST_IP, ""))
        binding.etPort.setText(
            prefs.getInt(TvTouchApp.KEY_CONTROL_PORT, Protocol.DEFAULT_CONTROL_PORT).toString()
        )
        binding.etPin.setText(prefs.getString(TvTouchApp.KEY_LAST_PIN, ""))
        binding.switchTouchpadStart.isChecked = prefs.getBoolean(TvTouchApp.KEY_START_IN_TOUCHPAD, false)

        binding.rvDiscovered.layoutManager = LinearLayoutManager(this)
        binding.rvDiscovered.adapter = adapter

        nsdHelper = NsdHelper(this)

        binding.btnRefresh.setOnClickListener { startDiscovery() }
        binding.btnChangeRole.setOnClickListener {
            TvTouchApp.prefs(this).edit().remove(TvTouchApp.KEY_ROLE).apply()
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_FORCE_ROLE_PICKER, true)
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
            finish()
        }
        binding.btnConnect.setOnClickListener {
            val host = binding.etIp.text?.toString()?.trim().orEmpty()
            val port = binding.etPort.text?.toString()?.trim()?.toIntOrNull() ?: Protocol.DEFAULT_CONTROL_PORT
            if (host.isEmpty()) {
                Toast.makeText(this, "Введите IP-адрес телевизора", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            connectTo(host, port)
        }
    }

    override fun onStart() {
        super.onStart()
        startDiscovery()
    }

    override fun onStop() {
        nsdHelper.stopDiscovery()
        super.onStop()
    }

    private fun startDiscovery() {
        binding.tvEmptyDiscovery.visibility = View.VISIBLE
        binding.tvEmptyDiscovery.text = "Поиск телевизоров в локальной сети…"
        nsdHelper.startDiscovery { list ->
            runOnUiThread {
                adapter.submitList(list)
                binding.tvEmptyDiscovery.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun connectTo(host: String, port: Int) {
        val pin = binding.etPin.text?.toString()?.trim().orEmpty()
        val startInTouchpad = binding.switchTouchpadStart.isChecked
        TvTouchApp.prefs(this).edit()
            .putString(TvTouchApp.KEY_LAST_IP, host)
            .putInt(TvTouchApp.KEY_CONTROL_PORT, port)
            .putString(TvTouchApp.KEY_LAST_PIN, pin)
            .putBoolean(TvTouchApp.KEY_START_IN_TOUCHPAD, startInTouchpad)
            .apply()

        startActivity(
            Intent(this, RemoteControlActivity::class.java).apply {
                putExtra(RemoteControlActivity.EXTRA_HOST, host)
                putExtra(RemoteControlActivity.EXTRA_CONTROL_PORT, port)
                putExtra(RemoteControlActivity.EXTRA_PIN, pin)
                putExtra(RemoteControlActivity.EXTRA_START_TOUCHPAD, startInTouchpad)
            }
        )
    }

    private class DiscoveredTvAdapter(
        private val onClick: (DiscoveredTv) -> Unit
    ) : RecyclerView.Adapter<DiscoveredTvAdapter.VH>() {

        private val items = mutableListOf<DiscoveredTv>()

        fun submitList(newItems: List<DiscoveredTv>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemDiscoveredTvBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            )
            return VH(binding)
        }

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])

        override fun getItemCount(): Int = items.size

        inner class VH(private val b: ItemDiscoveredTvBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(tv: DiscoveredTv) {
                b.tvName.text = tv.displayName
                b.tvAddress.text = "${tv.host}:${tv.port}"
                b.root.setOnClickListener { onClick(tv) }
            }
        }
    }
}
