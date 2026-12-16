CREATE TABLE product
(
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    name       VARCHAR(200) NOT NULL,
    price      BIGINT       NOT NULL,
    stock      INT          NOT NULL,
    created_at DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id)
) ENGINE = InnoDB;

CREATE TABLE orders
(
    id          BIGINT      NOT NULL AUTO_INCREMENT,
    user_id     BIGINT      NOT NULL,
    product_id  BIGINT      NOT NULL,
    quantity    INT         NOT NULL,
    total_price BIGINT      NOT NULL,
    status      VARCHAR(20) NOT NULL,
    created_at  DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    -- 상품별 판매 수량 집계(정합성 리포트)용
    INDEX idx_orders_product_id (product_id),
    -- "내 주문 목록" 조회용: 동등 조건(user_id) 앞, 범위/정렬(created_at) 뒤
    INDEX idx_orders_user_id_created_at (user_id, created_at)
) ENGINE = InnoDB;

-- 타임딜 상품: 재고 100개
INSERT INTO product (id, name, price, stock)
VALUES (1, '[타임딜] 무선 이어폰', 39000, 100);
