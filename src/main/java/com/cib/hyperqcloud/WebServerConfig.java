package com.cib.hyperqcloud;

import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WebServerConfig {
    @Bean
    TomcatServletWebServerFactory webServerFactory() {
        var factory = new TomcatServletWebServerFactory();
        // The NIO selector wakeup pipe fails with AF_UNIX on this Windows/JDK 27 host.
        // Tomcat's supported asynchronous connector uses Windows completion ports.
        factory.setProtocol("org.apache.coyote.http11.Http11Nio2Protocol");
        return factory;
    }
}
