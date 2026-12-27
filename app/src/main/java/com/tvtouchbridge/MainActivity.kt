package com.tvtouchbridge

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.tvtouchbridge.client.PhoneClientActivity
import com.tvtouchbridge.databinding.ActivityMainBinding
import com.tvtouchbridge.network.NetworkUtils
import com.tvtouchbridge.server.TvServerActivity

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val isTv = NetworkUtils.isTvDevice(this)
        binding.tvHint.text = if (isTv) {
            "Обнаружено устройство ТВ — рекомендуется режим «Телевизор (Сервер)»."
        } else {
            "Выберите роль этого устройства в связке ТВ ↔ Телефон."
        }

        binding.cardTvMode.setOnClickListener {
            TvTouchApp.prefs(this).edit().putString(TvTouchApp.KEY_ROLE, "tv").apply()
            startActivity(Intent(this, TvServerActivity::class.java))
        }

        binding.cardPhoneMode.setOnClickListener {
            TvTouchApp.prefs(this).edit().putString(TvTouchApp.KEY_ROLE, "phone").apply()
            startActivity(Intent(this, PhoneClientActivity::class.java))
        }

        if (isTv) {
            binding.cardTvMode.requestFocus()
        } else {
            binding.cardPhoneMode.requestFocus()
        }
    }
}
