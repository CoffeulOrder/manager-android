package com.ormo.manager.network

/**
 * 서버 주소. 바꿀 때는 여기 한 곳만 고친다(FE·BE 연동 가이드의 API BASE URL).
 * 키나 비밀값은 앱에 두지 않는다.
 */
object ServerConfig {
    const val BASE_URL = "https://api.orso.it.kr"

    /**
     * 서버를 쓸지. 백엔드에서 테스트 계정을 받으면 true로 바꾼다. 지금 서버에 붙은 것은 로그인 · 영업 상태 · 주문 조회와 처리 · 환불 · 메뉴 품절 · 점검과 필수 업데이트 안내다.
     * false면 아무 값이나 통과하는 임시 로그인과 예시 데이터다. true여도 메뉴 추가 · 수정과 매출은 아직 연결 전이다.
     * true에서 영업 상태를 바꾸거나 주문을 처리하면 실제 서버의 값이 바뀌고 고객에게 알림이 갈 수 있다.
     */
    const val USE_SERVER = false
}
