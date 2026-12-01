package com.studyagent.api.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Ops 失败告警配置。
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "ops.alert")
public class OpsAlertProperties {

    /** 总开关；默认关闭，部署后由环境变量显式打开 */
    private boolean enabled = false;

    /** 只打日志不发飞书，用于上线前核对 */
    private boolean dryRun = true;

    private String env = "online";

    /** 是否播报 INIT / 深度理解 / 澄清阶段失败 */
    private boolean includePreRun = true;

    /** 是否播报 AI Detection / Humanizer / Materials 失败 */
    private boolean includeCapability = true;

    /** 每分钟最多发送条数；<=0 表示不限制 */
    private int maxPerMinute = 8;
}
