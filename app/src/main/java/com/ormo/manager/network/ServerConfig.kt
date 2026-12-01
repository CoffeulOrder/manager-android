package com.ormo.manager.network

import com.ormo.manager.BuildConfig

/**
 * 서버 주소. 바꿀 때는 여기 한 곳만 고친다(FE·BE 연동 가이드의 API BASE URL).
 * 키나 비밀값은 앱에 두지 않는다.
 */
object ServerConfig {
    const val BASE_URL = "https://api.orso.it.kr"

    /**
     * 실제 서버 사용은 빌드 시 -Pormo.realBackend=true로 선택한다.
     * false면 아무 값이나 통과하는 임시 로그인과 예시 데이터다. true여도 메뉴 추가 · 수정과 매출은 아직 연결 전이다.
     * true에서 영업 상태를 바꾸거나 주문을 처리하면 실제 서버의 값이 바뀌고 고객에게 알림이 갈 수 있다.
     */
    const val USE_SERVER = BuildConfig.USE_REAL_BACKEND
}
