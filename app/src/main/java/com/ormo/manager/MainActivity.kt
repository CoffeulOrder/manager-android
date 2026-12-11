package com.ormo.manager

import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ormo.manager.data.InMemorySalesSource
import com.ormo.manager.network.ServerConfig
import com.ormo.manager.data.LocalMenuPhotoStore
import com.ormo.manager.domain.ORMO_BUSINESS_INFO
import com.ormo.manager.network.connectivityFlow
import com.ormo.manager.ui.AuthScreen
import com.ormo.manager.ui.AuthStep
import com.ormo.manager.ui.LoginViewModel
import com.ormo.manager.ui.ManagerScreen
import com.ormo.manager.ui.OrderViewModel
import com.ormo.manager.ui.PinViewModel
import com.ormo.manager.ui.SalesViewModel
import com.ormo.manager.ui.ServiceViewModel
import com.ormo.manager.ui.SettingsViewModel
import com.ormo.manager.ui.theme.OrmoTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 라이트 테마 전용: 기기가 다크 모드여도 상태바 아이콘을 어둡게 둔다.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        hideSystemBars(window)
        // 새 주문을 놓치지 않도록 화면 자동 잠금을 막는다.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 태블릿의 음량 버튼이 알림음(미디어) 음량을 조절하게 한다.
        volumeControlStream = AudioManager.STREAM_MUSIC
        // 점검 · 필수 업데이트는 로그인 전에도, 화면이 보이는 동안 계속 묻는다.
        (application as OrmoApplication).appStatus?.let { appStatus ->
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    while (true) {
                        appStatus.check()
                        delay(appStatus.nextCheckMillis)
                    }
                }
            }
        }
        setContent {
            OrmoTheme {
                val app = application as OrmoApplication
                // 서버를 쓸지는 ServerConfig.USE_SERVER
                val loginViewModel: LoginViewModel = viewModel { LoginViewModel(app.authGateway, app.loginAttempts) }
                val auth by loginViewModel.uiState.collectAsStateWithLifecycle()
                // 2차 비밀번호는 로그인한 계정 것이다. 로그인 화면으로 나오면(로그아웃 · 비밀번호 변경 · 만료) 비운다.
                val pinViewModel: PinViewModel = viewModel { PinViewModel(app.pinGateway, app.pinAttempts) }
                if (auth.step != AuthStep.SIGNED_IN) {
                    LaunchedEffect(Unit) { pinViewModel.reset() }
                    AuthScreen(viewModel = loginViewModel, businessInfo = ORMO_BUSINESS_INFO)
                } else {
                    // 주문 데이터는 로그인한 뒤에 만든다(자동 취소 시간이 로그인 화면에서 흐르지 않게).
                    val viewModel: OrderViewModel = viewModel(factory = OrderViewModel.Factory)
                    val settingsViewModel: SettingsViewModel = viewModel { SettingsViewModel(app.pickupHoldGateway) }
                    val serviceViewModel: ServiceViewModel = viewModel { ServiceViewModel(app.serviceStatus) }
                    // 서버를 쓰면 서버 매출(B24). BE `develop`에 매출 API가 반영되기 전에는 "불러오지 못했어요"가 보인다.
                    val salesViewModel: SalesViewModel = viewModel {
                        SalesViewModel(if (ServerConfig.USE_SERVER) app.salesSource else InMemorySalesSource())
                    }
                    // 백엔드를 붙일 때 사진 올리기 구현으로 바꾼다.
                    val photoStore = remember { LocalMenuPhotoStore(File(cacheDir, "menu_photos")) }
                    val connectivity = remember { connectivityFlow(applicationContext) }
                    LaunchedEffect(viewModel) { connectivity.collect(viewModel::onConnectionChange) }
                    // 이 화면에 들어올 때(로그인할 때)마다 주문을 불러온다.
                    LaunchedEffect(viewModel) { viewModel.reload() }
                    ManagerScreen(
                        viewModel = viewModel,
                        pinViewModel = pinViewModel,
                        settingsViewModel = settingsViewModel,
                        serviceViewModel = serviceViewModel,
                        salesViewModel = salesViewModel,
                        photoStore = photoStore,
                        loginViewModel = loginViewModel,
                        storeName = auth.storeName,
                        businessInfo = ORMO_BUSINESS_INFO,
                        onLogout = {
                            settingsViewModel.resetPickupHold()
                            loginViewModel.logout()
                        },
                    )
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars(window)
    }
}

/** Figma처럼 상단 바가 화면 맨 위에 오도록 시스템 바를 숨긴다. 화면 가장자리를 밀면 잠시 나타난다. */
fun hideSystemBars(window: Window) {
    WindowCompat.getInsetsController(window, window.decorView).apply {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }
}
