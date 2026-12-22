package com.autochess.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.autochess.R
import com.autochess.chess.ChessGame
import com.autochess.config.AppPreferences
import com.autochess.config.InputMode
import com.autochess.databinding.ActivityMainBinding
import com.autochess.engine.EngineManager
import com.autochess.service.AutoChessAccessibilityService
import com.autochess.service.AutoPlayRuntime
import com.autochess.service.ScreenCaptureService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPreferences

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshPermissionsUi()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = AppPreferences(this)

        bindPreferencesToUi()
        bindClickListeners()
        observeRuntimeState()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionsUi()
    }

    private fun bindPreferencesToUi() {
        binding.switchMaster.isChecked = prefs.isMasterEnabled
        binding.switchAskOnOpen.isChecked = prefs.askOnChessAppOpen
        binding.switchWatchLichess.isChecked = prefs.watchLichess
        binding.switchBoardLock.isChecked = prefs.showBoardLockIndicator

        when (prefs.thinkTimeMs) {
            in 0..320 -> binding.rbThinkFast.isChecked = true
            in 321..650 -> binding.rbThinkStrong.isChecked = true
            else -> binding.rbThinkMax.isChecked = true
        }

        when (prefs.inputMode) {
            InputMode.AUTO -> binding.rbInputAuto.isChecked = true
            InputMode.TAP_TAP -> binding.rbInputTap.isChecked = true
            InputMode.DRAG -> binding.rbInputDrag.isChecked = true
        }
    }

    private fun bindClickListeners() {
        binding.switchMaster.setOnCheckedChangeListener { _, checked ->
            prefs.isMasterEnabled = checked
            if (!checked && AutoPlayRuntime.state.value.captureReady) {
                ScreenCaptureService.stopAll(this)
            }
            refreshStatusSummary()
        }

        binding.switchAskOnOpen.setOnCheckedChangeListener { _, checked ->
            prefs.askOnChessAppOpen = checked
        }

        binding.switchWatchLichess.setOnCheckedChangeListener { _, checked ->
            prefs.watchLichess = checked
        }

        binding.switchBoardLock.setOnCheckedChangeListener { _, checked ->
            prefs.showBoardLockIndicator = checked
        }

        binding.rgThinkTime.setOnCheckedChangeListener { _, checkedId ->
            prefs.thinkTimeMs = when (checkedId) {
                R.id.rbThinkFast -> 250
                R.id.rbThinkMax -> 900
                else -> 450
            }
        }

        binding.rgInputMode.setOnCheckedChangeListener { _, checkedId ->
            prefs.inputMode = when (checkedId) {
                R.id.rbInputTap -> InputMode.TAP_TAP
                R.id.rbInputDrag -> InputMode.DRAG
                else -> InputMode.AUTO
            }
        }

        binding.btnEnableA11y.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "Find 'Auto Chess Assistant' and turn it ON", Toast.LENGTH_LONG).show()
        }

        binding.btnEnableOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.btnEnableNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.btnPreArmCapture.setOnClickListener {
            val current = AutoPlayRuntime.state.value
            if (current.captureReady) {
                ScreenCaptureService.stopAll(this)
            } else {
                if (!isAccessibilityEnabled() || !Settings.canDrawOverlays(this)) {
                    Toast.makeText(
                        this,
                        "Enable Accessibility & Display Over Other Apps first",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                prefs.isMasterEnabled = true
                binding.switchMaster.isChecked = true
                val intent = Intent(this, ProjectionPermissionActivity::class.java).apply {
                    putExtra(ProjectionPermissionActivity.EXTRA_START_AUTO_PLAY, false)
                }
                startActivity(intent)
            }
        }

        binding.btnOpenChessCom.setOnClickListener {
            val launch = packageManager.getLaunchIntentForPackage(AppPreferences.CHESS_COM_PACKAGE)
            if (launch != null) {
                startActivity(launch)
            } else {
                Toast.makeText(this, "Chess.com app is not installed on this phone", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnTestEngine.setOnClickListener {
            runEngineSelfTest()
        }
    }

    private fun observeRuntimeState() {
        lifecycleScope.launch {
            AutoPlayRuntime.state.collect { state ->
                if (state.captureReady) {
                    binding.btnPreArmCapture.text = "Stop Active"
                } else {
                    binding.btnPreArmCapture.text = "Turn On Now"
                }
                refreshStatusSummary()
            }
        }
    }

    private fun refreshPermissionsUi() {
        val a11yOk = isAccessibilityEnabled()
        binding.tvA11yStatus.text = if (a11yOk) "Enabled ✓" else "Off — required to detect Chess.com & tap moves"
        binding.tvA11yStatus.setTextColor(
            ContextCompat.getColor(this, if (a11yOk) R.color.accent_green else R.color.text_secondary)
        )
        binding.btnEnableA11y.text = if (a11yOk) "Settings" else "Enable"

        val overlayOk = Settings.canDrawOverlays(this)
        binding.tvOverlayStatus.text = if (overlayOk) "Enabled ✓" else "Off — required for Chess.com popup & HUD"
        binding.tvOverlayStatus.setTextColor(
            ContextCompat.getColor(this, if (overlayOk) R.color.accent_green else R.color.text_secondary)
        )
        binding.btnEnableOverlay.text = if (overlayOk) "Settings" else "Enable"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.rowNotifications.visibility = View.VISIBLE
            val notifOk = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            binding.tvNotifStatus.text = if (notifOk) "Allowed ✓" else "Allow notification for active session"
            binding.tvNotifStatus.setTextColor(
                ContextCompat.getColor(this, if (notifOk) R.color.accent_green else R.color.text_secondary)
            )
            binding.btnEnableNotif.isEnabled = !notifOk
            binding.btnEnableNotif.text = if (notifOk) "Done" else "Allow"
        } else {
            binding.rowNotifications.visibility = View.GONE
        }

        refreshStatusSummary()
    }

    private fun refreshStatusSummary() {
        val a11yOk = isAccessibilityEnabled()
        val overlayOk = Settings.canDrawOverlays(this)
        val st = AutoPlayRuntime.state.value

        binding.tvLiveStatus.text = when {
            !a11yOk || !overlayOk -> "Status: Enable Accessibility & Overlay below to get started"
            !prefs.isMasterEnabled -> "Status: Turned OFF — flip switch above to arm"
            st.autoPlayActive -> "Status: ${st.statusText} ${if (st.detailText.isNotBlank()) "• ${st.detailText}" else ""}"
            st.captureReady -> "Status: Armed & Ready ✓ — Open Chess.com to start"
            else -> "Status: Ready ✓ — Open Chess.com and tap 'Yes, Auto-Play' when asked"
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (AutoChessAccessibilityService.instance != null) return true
        val expected = "$packageName/${AutoChessAccessibilityService::class.java.name}"
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) || it.contains("AutoChessAccessibilityService") }
    }

    private fun runEngineSelfTest() {
        binding.btnTestEngine.isEnabled = false
        binding.tvEngineTestResult.text = "Testing engine..."

        lifecycleScope.launch {
            val testEngine = EngineManager(this@MainActivity)
            try {
                val ok = testEngine.initialize()
                if (!ok) {
                    binding.tvEngineTestResult.text = "Engine failed to initialize"
                    return@launch
                }
                // Classic tactical test position (White to move, mate/winning line)
                val game = ChessGame.fromFen("r1bqkb1r/pppp1ppp/2n2n2/4p2Q/2B1P3/8/PPPP1PPP/RNB1K1NR w KQkq - 4 4")
                val res = testEngine.findBestMove(game, 350)
                if (res != null) {
                    val eval = when {
                        res.mateIn != null -> "Mate in ${res.mateIn}"
                        res.scoreCp != null -> String.format("%+.2f", res.scoreCp / 100.0)
                        else -> "ok"
                    }
                    binding.tvEngineTestResult.text =
                        "${res.engineName} ✓  Found ${res.bestMove.toDisplayString()} ($eval, depth ${res.depth})"
                    binding.tvEngineTestResult.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.accent_green)
                    )
                } else {
                    binding.tvEngineTestResult.text = "Engine returned no move"
                }
            } catch (e: Exception) {
                binding.tvEngineTestResult.text = "Test error: ${e.message}"
            } finally {
                testEngine.shutdown()
                binding.btnTestEngine.isEnabled = true
            }
        }
    }
}
