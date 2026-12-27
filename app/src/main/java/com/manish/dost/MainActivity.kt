package com.manish.dost

import android.Manifest
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        fun title(text: String, size: Float) = TextView(this).apply {
            this.text = text; textSize = size; gravity = Gravity.CENTER
            setPadding(0, 16, 0, 16)
        }
        fun button(text: String, action: () -> Unit) = Button(this).apply {
            this.text = text; textSize = 18f
            setOnClickListener { action() }
        }

        layout.addView(title("🎙️ दोस्त Assistant", 30f))
        layout.addView(title(
            "पहले नीचे वाली permissions दे दीजिए, फिर “सुनना शुरू करो” दबाकर बोलिए:\n\n" +
            "• Hey दोस्त, flashlight on करो\n" +
            "• Hey दोस्त, मेरा phone lock करो\n" +
            "• Hey दोस्त, मम्मी को phone लगाओ\n" +
            "• Hey दोस्त, WhatsApp खोलो\n" +
            "• Hey दोस्त, music चलाओ", 17f))

        layout.addView(button("1. Mic, Contacts, Call permission दो") { requestPermissions() })
        layout.addView(button("2. Phone lock के लिए Device Admin चालू करो") { enableDeviceAdmin() })
        layout.addView(button("3. Battery restriction हटाओ (background के लिए)") { requestBatteryExemption() })
        layout.addView(button("▶ सुनना शुरू करो") { startAssistant() })
        layout.addView(button("⏹ सुनना बंद करो") {
            stopService(Intent(this, AssistantService::class.java))
            toast("दोस्त बंद हो गया")
        })

        setContentView(ScrollView(this).apply { addView(layout) })
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun requestPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS
        )
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(perms.toTypedArray(), 1)
    }

    private fun enableDeviceAdmin() {
        val admin = ComponentName(this, DostDeviceAdminReceiver::class.java)
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (dpm.isAdminActive(admin)) { toast("Device Admin पहले से चालू है"); return }
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
            putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "“Hey दोस्त, phone lock करो” command के लिए यह permission चाहिए।")
        }
        startActivity(intent)
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Battery restriction पहले से हटी हुई है"); return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun startAssistant() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("पहले mic permission दो")
            requestPermissions()
            return
        }
        val intent = Intent(this, AssistantService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        toast("दोस्त सुन रहा है — बोलिए “Hey दोस्त”")
    }
}
