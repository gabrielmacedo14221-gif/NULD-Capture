package com.nuld.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val requestCapture = 4102

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFFF4F6F8.toInt())
        }

        val title = TextView(this).apply {
            text = "NULD Capture"
            textSize = 26f
            setTextColor(0xFF17212B.toInt())
        }
        root.addView(title, matchWrap())

        val description = TextView(this).apply {
            text = "Captura a tela do Android com MediaProjection e envia o vídeo H.264 ao Termux pelo endereço local 127.0.0.1:10000. O Termux converte o vídeo para PS2V e entrega ao NULD Link."
            textSize = 16f
            setTextColor(0xFF34495E.toInt())
            setPadding(0, pad / 2, 0, pad)
        }
        root.addView(description, matchWrap())

        status = TextView(this).apply {
            text = "Estado: parado\n\nAbra o servidor no Termux antes de iniciar a captura."
            textSize = 15f
            setTextColor(0xFF263238.toInt())
            setPadding(0, pad / 2, 0, pad)
        }
        root.addView(status, matchWrap())

        val start = Button(this).apply {
            text = "Iniciar captura da tela"
            setOnClickListener { requestScreenCapture() }
        }
        root.addView(start, matchWrap())

        val stop = Button(this).apply {
            text = "Parar captura"
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java).apply {
                    action = CaptureService.ACTION_STOP
                })
                status.text = "Estado: solicitação de parada enviada."
            }
        }
        root.addView(stop, matchWrap())

        val note = TextView(this).apply {
            text = "\nImportante:\n• Ao aparecer a tela do Android, autorize o compartilhamento da tela.\n• Escolha a tela inteira para o primeiro teste.\n• Deixe o Winlator em primeiro plano.\n• A notificação permanente indica que a captura está ativa.\n• O vídeo não é salvo no aparelho; ele é enviado ao Termux."
            textSize = 14f
            setTextColor(0xFF52616B.toInt())
        }
        root.addView(note, matchWrap())

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    private fun matchWrap(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = (8 * resources.displayMetrics.density).toInt()
        }

    private fun requestScreenCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), requestCapture)
    }

    @Deprecated("Activity result is kept compatible with the minimal no-dependency app")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != requestCapture) return
        if (resultCode != RESULT_OK || data == null) {
            status.text = "Estado: permissão de captura não concedida."
            return
        }
        val service = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACTION_START
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(service)
        else startService(service)
        status.text = "Estado: iniciando. Confirme a notificação do NULD Capture.\n\nO app tentará conectar ao Termux em 127.0.0.1:10000."
    }
}
