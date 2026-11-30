package com.axonlink.ai.daoindex.sqlinspect.batch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

/** 单条 SQL 分析、通知、回放邮件等业务共用的异步执行器。 */
@Configuration
@EnableAsync
@EnableScheduling
public class BatchAsyncConfig {

    private static final Logger log = LoggerFactory.getLogger(BatchAsyncConfig.class);

    /** 保留已有任务使用的执行器名称、容量和停机等待策略。 */
    @Bean(name = "diiBatchExecutor")
    public Executor diiBatchExecutor() {
        ThreadPoolTaskExecutor ex = new ThreadPoolTaskExecutor();
        ex.setCorePoolSize(2);
        ex.setMaxPoolSize(4);
        ex.setQueueCapacity(8);
        ex.setThreadNamePrefix("dii-batch-");
        ex.setKeepAliveSeconds(60);
        ex.setWaitForTasksToCompleteOnShutdown(true);
        ex.setAwaitTerminationSeconds(60);
        ex.initialize();
        log.info("[dii-batch] 共享异步线程池初始化完成：core=2 max=4 queue=8");
        return ex;
    }
}
