package com.ormo.manager

import android.app.Application
import com.ormo.manager.auth.AuthGateway
import com.ormo.manager.auth.FakeAuthGateway
import com.ormo.manager.auth.KeystoreSessionStore
import com.ormo.manager.auth.ServerAuthGateway
import com.ormo.manager.auth.SessionManager
import com.ormo.manager.data.MenuGateway
import com.ormo.manager.data.OrderRepository
import com.ormo.manager.data.PickupHoldGateway
import com.ormo.manager.data.ServerMenuRepository
import com.ormo.manager.data.ServerOrderRepository
import com.ormo.manager.data.ServerStoreGateway
import com.ormo.manager.data.StoreGateway
import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ServerConfig
import com.ormo.manager.network.defaultHttpClient
import com.ormo.manager.service.InMemoryServiceStatusSource
import com.ormo.manager.service.ServerAppStatus
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** 화면이 다시 만들어져도 하나만 있어야 하는 것을 여기서 만든다. */
class OrmoApplication : Application() {

    /** 점검 · 로그인 만료 · 업데이트 상태 */
    val serviceStatus = InMemoryServiceStatusSource()

    /** 점검과 필수 업데이트를 서버에 묻는다. 서버를 쓰지 않으면 null */
    val appStatus: ServerAppStatus? by lazy {
        if (ServerConfig.USE_SERVER) {
            val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
            ServerAppStatus(ApiClient(baseUrl), version, serviceStatus)
        } else {
            null
        }
    }

    private val baseUrl: HttpUrl by lazy { ServerConfig.BASE_URL.toHttpUrl() }

    private val sessions: SessionManager by lazy {
        SessionManager(
            store = KeystoreSessionStore(this),
            refreshApi = ApiClient(baseUrl),
            onExpired = { serviceStatus.update { it.copy(sessionExpired = true) } },
        )
    }

    val authGateway: AuthGateway by lazy {
        if (ServerConfig.USE_SERVER) {
            ServerAuthGateway(ApiClient(baseUrl, accessToken = sessions::accessToken), sessions)
        } else {
            FakeAuthGateway()
        }
    }

    /** 서버를 쓰지 않으면 null */
    val storeGateway: StoreGateway? by lazy {
        if (ServerConfig.USE_SERVER) {
            ServerStoreGateway(signedInApi, storeId = { sessions.session?.storeId })
        } else {
            null
        }
    }

    val pickupHoldGateway: PickupHoldGateway? by lazy {
        if (ServerConfig.USE_SERVER) {
            PickupHoldGateway(signedInApi, storeId = { sessions.session?.storeId })
        } else {
            null
        }
    }

    /** 서버를 쓰지 않으면 null */
    val menuGateway: MenuGateway? by lazy {
        if (ServerConfig.USE_SERVER) {
            ServerMenuRepository(signedInApi, storeId = { sessions.session?.storeId })
        } else {
            null
        }
    }

    /** 서버를 쓰지 않으면 null */
    val orderRepository: OrderRepository? by lazy {
        if (ServerConfig.USE_SERVER) {
            ServerOrderRepository(signedInApi, storeId = { sessions.session?.storeId })
        } else {
            null
        }
    }

    /** 로그인한 뒤의 API용. 접근 토큰이 끝나면 갱신해 다시 보낸다. */
    private val signedInApi: ApiClient by lazy {
        ApiClient(
            baseUrl = baseUrl,
            accessToken = sessions::accessToken,
            http = defaultHttpClient().newBuilder().authenticator(sessions.authenticator()).build(),
        )
    }
}
