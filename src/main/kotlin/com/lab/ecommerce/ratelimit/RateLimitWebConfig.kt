package com.lab.ecommerce.ratelimit

import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * "어느 주소에 검사원(RateLimitInterceptor)을 세울지" 등록하는 설정. 앱이 시작할 때 한 번 실행된다.
 *
 * WebMvcConfigurer: Spring MVC 기본 설정은 그대로 두고 필요한 부분(여기선 인터셉터)만 덧붙이는 인터페이스.
 *
 * 주문 API(/orders)에만 건다. 상품 조회(/products/..)·실험 도구(/lab/..)·지표(/actuator/..)는 대상이 아니다.
 *   - 조회까지 막으면 "구매 버튼은 못 눌러도 상품은 볼 수 있는" 상태조차 깨진다
 *   - /lab/..을 막으면 k6가 실험 전 초기화를 못 한다
 * (RateLimitApiTest의 "주문이 아닌 API는 레이트리밋 대상이 아니다"가 이걸 확인한다)
 */
@Configuration
class RateLimitWebConfig(private val interceptor: RateLimitInterceptor) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        // "/orders"는 정확히 이 경로만. 하위 경로까지 넣으려면 "/orders/**"
        registry.addInterceptor(interceptor).addPathPatterns("/orders")
    }
}
