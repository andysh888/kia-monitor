package com.kiamonitor.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kiamonitor.app.ui.KiaMonitorApp
import com.kiamonitor.app.ui.MainViewModel
import com.kiamonitor.app.ui.theme.KiaMonitorTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            KiaMonitorTheme {
                val viewModel: MainViewModel = viewModel()
                KiaMonitorApp(viewModel)
            }
        }
    }
}
