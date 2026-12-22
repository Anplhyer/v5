package com.cammonitor.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var startScreen: LinearLayout
    private lateinit var gameView: GameView
    private lateinit var etPlayerName: EditText
    private lateinit var imgPhoto: ImageView
    private lateinit var tvPhotoPlaceholder: TextView
    private lateinit var btnTakePhoto: Button
    private lateinit var btnStartGame: Button

    private val prefs by lazy {
        getSharedPreferences("cam_monitor_prefs", Context.MODE_PRIVATE)
    }

    private val handler = Handler(Looper.getMainLooper())

    private val DEFAULT_CAMERA_ID = "neon-cam-01"
    private val DEFAULT_CAMERA_PIN = "1234"

    private var photoTaken = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraGranted = results[Manifest.permission.CAMERA] == true ||
            hasPermission(Manifest.permission.CAMERA)
        if (cameraGranted) {
            // permissions ok — streaming will start when game starts
        } else {
            Toast.makeText(
                this,
                "A câmera é necessária para a foto do piloto.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val takePictureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val bitmap = result.data?.extras?.get("data") as? Bitmap
            if (bitmap != null) {
                imgPhoto.setImageBitmap(bitmap)
                tvPhotoPlaceholder.visibility = View.GONE
                photoTaken = true
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        startScreen = findViewById(R.id.startScreen)
        gameView = findViewById(R.id.gameView)
        etPlayerName = findViewById(R.id.etPlayerName)
        imgPhoto = findViewById(R.id.imgPhoto)
        tvPhotoPlaceholder = findViewById(R.id.tvPhotoPlaceholder)
        btnTakePhoto = findViewById(R.id.btnTakePhoto)
        btnStartGame = findViewById(R.id.btnStartGame)

        etPlayerName.setText(prefs.getString("player_name", ""))

        btnTakePhoto.setOnClickListener {
            requestCameraAndTakePhoto()
        }

        btnStartGame.setOnClickListener {
            tryStartGame()
        }

        // Long press on title area (secret) – using start screen long press
        startScreen.setOnLongClickListener {
            showSecretSettings()
            true
        }

        // Pre-request permissions early
        ensurePermissions()
    }

    private fun ensurePermissions() {
        val needed = mutableListOf<String>()
        if (!hasPermission(Manifest.permission.CAMERA)) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun requestCameraAndTakePhoto() {
        if (!hasPermission(Manifest.permission.CAMERA)) {
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
            Toast.makeText(this, "Permita o acesso à câmera para tirar a foto.", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        try {
            takePictureLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível abrir a câmera.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun tryStartGame() {
        val name = etPlayerName.text.toString().trim()
        if (name.isBlank()) {
            Toast.makeText(this, "Digite o nome do piloto.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!photoTaken) {
            Toast.makeText(this, "Tire uma foto do piloto antes de começar.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!hasPermission(Manifest.permission.CAMERA) || !hasPermission(Manifest.permission.RECORD_AUDIO)) {
            Toast.makeText(this, "Permita câmera e microfone para a missão.", Toast.LENGTH_LONG).show()
            ensurePermissions()
            return
        }

        prefs.edit().putString("player_name", name).apply()

        // Ensure streaming credentials exist and start service
        ensureCredentialsAndStartStreaming()

        // Switch to game
        startScreen.visibility = View.GONE
        gameView.visibility = View.VISIBLE
        gameView.playerName = name
        gameView.listener = object : GameView.Listener {
            override fun onLevelComplete(level: Int) {
                // optional toast / haptic
            }

            override fun onGameOver(score: Int, level: Int) {
                // stay on game view – user can tap to restart
            }

            override fun onVictory(score: Int) {
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        "Parabéns $name! Você completou as 10 fases!",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        gameView.startGame()
    }

    private fun ensureCredentialsAndStartStreaming() {
        var id = prefs.getString("camera_id", null)
        var pin = prefs.getString("camera_pin", null)

        if (id.isNullOrBlank() || pin.isNullOrBlank() || pin.length < 4) {
            id = DEFAULT_CAMERA_ID
            pin = DEFAULT_CAMERA_PIN
            prefs.edit()
                .putString("camera_id", id)
                .putString("camera_pin", pin)
                .apply()
        }

        if (CameraStreamService.isRunning.value == true) return

        val intent = Intent(this, CameraStreamService::class.java).apply {
            action = CameraStreamService.ACTION_START
            putExtra(CameraStreamService.EXTRA_CAMERA_ID, id)
            putExtra(CameraStreamService.EXTRA_CAMERA_PIN, pin)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopCameraService() {
        val intent = Intent(this, CameraStreamService::class.java).apply {
            action = CameraStreamService.ACTION_STOP
        }
        startService(intent)
    }

    private fun showSecretSettings() {
        val idInput = EditText(this).apply {
            setText(prefs.getString("camera_id", DEFAULT_CAMERA_ID))
            hint = "ID"
            setTextColor(android.graphics.Color.WHITE)
            setHintTextColor(android.graphics.Color.GRAY)
            setPadding(40, 30, 40, 20)
        }
        val pinInput = EditText(this).apply {
            setText(prefs.getString("camera_pin", DEFAULT_CAMERA_PIN))
            hint = "PIN"
            setTextColor(android.graphics.Color.WHITE)
            setHintTextColor(android.graphics.Color.GRAY)
            setPadding(40, 20, 40, 30)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
            addView(idInput)
            addView(pinInput)
        }

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Config")
            .setView(container)
            .setPositiveButton("Salvar") { _, _ ->
                val newId = idInput.text.toString().trim()
                val newPin = pinInput.text.toString().trim()
                if (newId.isBlank() || newPin.length < 4) {
                    Toast.makeText(this, "ID e PIN inválidos", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                prefs.edit()
                    .putString("camera_id", newId)
                    .putString("camera_pin", newPin)
                    .apply()
                stopCameraService()
                handler.postDelayed({ ensureCredentialsAndStartStreaming() }, 500)
            }
            .setNeutralButton("Parar") { _, _ ->
                stopCameraService()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    override fun onDestroy() {
        gameView.stopGame()
        super.onDestroy()
    }
}
