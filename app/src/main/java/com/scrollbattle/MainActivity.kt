package com.scrollbattle

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import com.scrollbattle.data.DefaultScrollBattleRepository
import com.scrollbattle.theme.ScrollBattleTheme

class MainActivity : ComponentActivity() {

    private val targetDestination = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)

        // Pauses tracking while UPI apps are open so payments are not blocked.
        com.scrollbattle.service.PaymentGuardService.start(applicationContext)

        enableEdgeToEdge()

        setContent {
            ScrollBattleTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MainNavigation(
                        pendingDestination = targetDestination.value,
                        onClearPendingDestination = { targetDestination.value = null }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val dest = intent?.getStringExtra("destination")
        if (dest != null) {
            targetDestination.value = dest
        }
    }

    override fun onResume() {
        super.onResume()
        DefaultScrollBattleRepository.getInstance(applicationContext).refreshPermissions(applicationContext)
    }
}
