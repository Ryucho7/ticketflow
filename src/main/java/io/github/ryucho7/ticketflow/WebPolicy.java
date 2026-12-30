package io.github.ryucho7.ticketflow;

import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.servlet.config.annotation.*;

/** 개발 화면의 출처 한 개만 허용한다. 공개 AWS 경로는 API Gateway가 CORS를 처리한다. */
@Configuration
class WebPolicy implements WebMvcConfigurer {
    @Value("${ticket.origin}") String origin;
    public void addCorsMappings(CorsRegistry registry){
        registry.addMapping("/api/**").allowedOrigins(origin).allowedMethods("GET","POST")
                .allowedHeaders("Content-Type","X-Visit").maxAge(600);
    }
}
