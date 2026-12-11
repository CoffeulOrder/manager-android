package com.ormo.manager.network

import com.ormo.manager.BuildConfig

/**
 * 서버 주소. 바꿀 때는 여기 한 곳만 고친다(FE·BE 연동 가이드의 API BASE URL).
 * 키나 비밀값은 앱에 두지 않는다.
 */
object ServerConfig {
    const val BASE_URL = "https://api.orso.it.kr"

    /**
     * release 빌드는 실제 서버를 쓰고, debug 빌드는 -Pormo.realBackend=true를 줄 때만 쓴다.
     * false면 아무 값이나 통과하는 임시 로그인과 예시 데이터다. true여도 메뉴 추가 · 수정은 서버에 API가 없고,
     * 매출은 BE에 매출 API가 반영되기 전에는 불러오지 못한다(docs/BE-화면-차이.md의 연결 현황).
     * true에서 영업 상태를 바꾸거나 주문을 처리하면 실제 서버의 값이 바뀌고 고객에게 알림이 갈 수 있다.
     */
    const val USE_SERVER = BuildConfig.USE_REAL_BACKEND
}
