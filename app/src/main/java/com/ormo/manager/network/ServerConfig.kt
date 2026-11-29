package com.ormo.manager.network

/**
 * 서버 주소. 바꿀 때는 여기 한 곳만 고친다(FE·BE 연동 가이드의 API BASE URL).
 * 키나 비밀값은 앱에 두지 않는다.
 */
object ServerConfig {
    const val BASE_URL = "https://api.orso.it.kr"

    /**
     * 서버 직원 로그인을 쓸지. 백엔드에서 테스트 계정을 받으면 true로 바꾼다.
     * false면 아무 값이나 통과하는 임시 로그인이다. true여도 주문 · 메뉴 · 매출은 아직 예시 데이터다.
     */
    const val USE_SERVER_LOGIN = false
}
