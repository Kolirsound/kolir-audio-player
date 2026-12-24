// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/**
 * Запрашивает у пользователя согласие на захват звука (системный диалог MediaProjection),
 * затем запускает [CaptureEqService]. Без согласия захват не начинается.
 */
class CaptureEqActivity : Activity() {

    private val requestCapture = 4101
    private val requestAudio = 4102

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, "Захват звука доступен с Android 10", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            askCapture()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), requestAudio)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == requestAudio) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                askCapture()
            } else {
                Toast.makeText(this, "Без разрешения на запись захват не запустится", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun askCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), requestCapture)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == requestCapture) {
            if (resultCode == RESULT_OK && data != null) {
                val intent = Intent(this, CaptureEqService::class.java)
                    .setAction(CaptureEqService.ACTION_START)
                    .putExtra(CaptureEqService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(CaptureEqService.EXTRA_DATA, data)
                startForegroundService(intent)
            } else {
                Toast.makeText(this, "Захват отменён", Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }
}
