package com.myzhgjb.idempotent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 幂等执行器演示服务：保证同一个业务动作无论被提交多少次，外部副作用只发生一次。
 */
@SpringBootApplication
public class IdempotentExecutorApplication {

    public static void main(String[] args) {
        SpringApplication.run(IdempotentExecutorApplication.class, args);
    }
}
