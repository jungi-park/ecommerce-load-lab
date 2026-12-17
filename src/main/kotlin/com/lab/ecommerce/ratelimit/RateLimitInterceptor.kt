package com.lab.ecommerce.ratelimit

import com.lab.ecommerce.common.exception.RateLimitedException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Component
import org.springframework.web.servlet.HandlerInterceptor

/**
 * 주문 API 입구의 "검사원". 컨트롤러·서비스·DB 커넥션까지 가기 **전에** 레이트리밋을 검사한다.
 *
 * ## 인터셉터가 끼어드는 위치
 *   HTTP 요청 → (서블릿 필터들) → DispatcherServlet
 *     → 어느 컨트롤러 메서드가 받을지 결정 (핸들러 매핑)
 *     → [여기] preHandle()          예외를 던지면 컨트롤러는 실행되지 않는다
 *     → OrderController.place()     → OrderService → 재고 전략 → DB
 *
 * ## 왜 "DB 커넥션 전"이 핵심인가
 * 거절이 비싸면 레이트리밋이 서버를 지키지 못한다.
 *   - 여기서 거절: Redis 왕복 1번 ≈ 1ms, DB 커넥션은 건드리지도 않음
 *   - DB에서 막힘: 커넥션을 못 받으면 최대 3초 기다린 뒤 503 (Phase 1에서 본 장면)
 *
 * ## 필터가 아니라 인터셉터를 쓴 이유
 *   - WebMvcConfigurer에서 "/orders에만" 같은 경로 지정이 쉽다 (RateLimitWebConfig)
 *   - 여기서 던진 예외도 @RestControllerAdvice(GlobalExceptionHandler)가 받는다
 *     → 429도 다른 에러(409, 503)와 같은 모양의 JSON 응답이 된다
 *     (서블릿 필터에서 던진 예외는 DispatcherServlet 바깥이라 ControllerAdvice가 받지 못한다)
 *
 * ## 실무에서는?
 * API 게이트웨이·Nginx(limit_req)에서 먼저 거르는 경우가 많다 (앱까지 오지도 않으니 더 싸다).
 * 앱에서는 "어떤 API인지" 같은 비즈니스 정보를 쓸 수 있다. 보통 둘 다 쓴다.
 */
@Component
class RateLimitInterceptor(private val limiter: TokenBucketRateLimiter) : HandlerInterceptor {

    /**
     * 컨트롤러 실행 직전에 호출된다.
     * - true  : 계속 진행 (컨트롤러 실행)
     * - 예외  : 진행 중단 → GlobalExceptionHandler가 응답을 만든다
     * (false를 돌려줘도 멈추지만, 그러면 응답 본문을 여기서 직접 써야 해서 예외 방식을 택했다)
     */
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        // 주문 "생성"(POST)만 제한한다. /orders에 GET이 생겨도 조회는 막지 않는다
        if (request.method != "POST") return true

        return when (val decision = limiter.tryAcquire()) {
            TokenBucketRateLimiter.Decision.Allowed -> true
            // 거절: 기다릴 시간을 담아 예외로 → 429 + Retry-After
            is TokenBucketRateLimiter.Decision.Rejected -> throw RateLimitedException(decision.retryAfterMs)
        }
    }
}
