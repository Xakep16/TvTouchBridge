package com.tvtouchbridge

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.tvtouchbridge.client.PhoneClientActivity
import com.tvtouchbridge.databinding.ActivityMainBinding
import com.tvtouchbridge.network.NetworkUtils
import com.tvtouchbridge.server.TvServerActivity

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val forcePicker = intent?.getBooleanExtra(EXTRA_FORCE_ROLE_PICKER, false) == true
        if (!forcePicker) {
            when (TvTouchApp.prefs(this).getString(TvTouchApp.KEY_ROLE, null)) {
                "tv" -> {
                    startActivity(Intent(this, TvServerActivity::class.java))
                    finish()
                    return
                }
                "phone" -> {
                    startActivity(Intent(this, PhoneClientActivity::class.java))
                    finish()
                    return
                }
            }
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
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

        val isTv = NetworkUtils.isTvDevice(this)
        binding.tvHint.text = if (isTv) {
            "Обнаружено устройство ТВ — рекомендуется режим «Телевизор (Сервер)». Выбор запомнится."
        } else {
            "Выберите роль этого устройства в связке ТВ ↔ Телефон. Выбор запомнится."
        }

        binding.cardTvMode.setOnClickListener {
            TvTouchApp.prefs(this).edit().putString(TvTouchApp.KEY_ROLE, "tv").apply()
            startActivity(Intent(this, TvServerActivity::class.java))
            finish()
        }

        binding.cardPhoneMode.setOnClickListener {
            TvTouchApp.prefs(this).edit().putString(TvTouchApp.KEY_ROLE, "phone").apply()
            startActivity(Intent(this, PhoneClientActivity::class.java))
            finish()
        }

        if (isTv) {
            binding.cardTvMode.requestFocus()
        } else {
            binding.cardPhoneMode.requestFocus()
        }
    }

    companion object {
        const val EXTRA_FORCE_ROLE_PICKER = "extra_force_role_picker"
    }
}
