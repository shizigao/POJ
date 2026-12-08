CREATE TABLE user (
                          id BIGINT NOT NULL AUTO_INCREMENT COMMENT '用户ID',
                          username VARCHAR(50) NOT NULL COMMENT '用户名',
                          password VARCHAR(255) NOT NULL COMMENT '密码哈希',
                          nickname VARCHAR(50) DEFAULT NULL COMMENT '用户昵称',
                          role VARCHAR(20) NOT NULL DEFAULT 'USER' COMMENT '用户角色',
                          create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
                              COMMENT '创建时间',
                          update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
                              ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
                          PRIMARY KEY (id),
                          UNIQUE KEY uk_username (username)
)
    DEFAULT CHARSET=utf8mb4
    COMMENT='用户表';


