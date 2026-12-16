package com.lab.ecommerce.support

import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import

/**
 * 통합 테스트 공통 설정: 실제 Spring 컨텍스트 + Testcontainers MySQL.
 * 모든 통합 테스트가 같은 설정을 쓰면 Spring이 컨텍스트를 캐시해서 재사용한다
 * (= 앱 기동 1번, MySQL 컨테이너 1개). 클래스마다 어노테이션이 다르면 컨텍스트가 새로 뜬다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig::class)
abstract class IntegrationTest
