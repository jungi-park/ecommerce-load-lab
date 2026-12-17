package com.lab.ecommerce.common.exception

/**
 * 레이트리밋 거절. RateLimitInterceptor가 던지고 GlobalExceptionHandler.rateLimited()가 429 응답으로 바꾼다.
 *
 * @param retryAfterMs 토큰 1개가 다시 찰 때까지 남은 ms → Retry-After 헤더(초 단위 올림)가 된다
 *
 * 예외로 알리는 이유: 인터셉터에서 응답을 직접 쓰지 않고, 다른 에러(409 품절, 503 과부하)와
 * 같은 곳(GlobalExceptionHandler)에서 같은 모양({code, message})의 응답을 만들기 위해.
 * (message는 로그용. 클라이언트에 나가는 문구는 핸들러가 따로 만든다)
 */
class RateLimitedException(val retryAfterMs: Long) :
    RuntimeException("rate limited: retryAfterMs=$retryAfterMs")
