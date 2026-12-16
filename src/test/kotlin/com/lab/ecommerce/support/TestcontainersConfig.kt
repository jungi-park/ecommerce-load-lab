package com.lab.ecommerce.support

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.utility.DockerImageName

/**
 * 통합 테스트용 MySQL + Redis.
 * - @ServiceConnection: 컨테이너의 접속 정보(포트 등)를 spring.datasource에 자동 연결
 * - 빈으로 등록하면 Spring 컨텍스트 캐시와 수명이 같아져서, 테스트 클래스가 여러 개여도 컨테이너는 1개만 뜬다
 * - 운영과 같은 MySQL 8.0을 쓴다: H2로는 MySQL의 락·격리 수준 동작을 재현할 수 없다
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfig {

    @Bean
    @ServiceConnection
    fun mysqlContainer(): MySQLContainer<*> =
        MySQLContainer(DockerImageName.parse("mysql:8.0"))
            .withDatabaseName("ecommerce")
            .withCommand("--character-set-server=utf8mb4", "--collation-server=utf8mb4_unicode_ci")

    /** name = "redis": 이미지 이름으로 어떤 서비스인지 알려 줘야 spring.data.redis에 연결된다 */
    @Bean
    @ServiceConnection(name = "redis")
    fun redisContainer(): GenericContainer<*> =
        GenericContainer(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379)
}
