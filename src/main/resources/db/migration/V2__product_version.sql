-- Phase 2 낙관적 락용 버전 컬럼.
-- "내가 읽은 뒤로 누가 바꿨는지"를 숫자 하나로 확인한다 (바뀔 때마다 +1).
ALTER TABLE product ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
