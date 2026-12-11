/*
 * Единственная активити приложения KIA Monitor.
 * Настраивает edge-to-edge отображение и размещает корневой Compose-интерфейс
 * с общей темой и главной ViewModel.
 */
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
    /** Настраивает edge-to-edge и устанавливает Compose-контент с темой и главным экраном. */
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
