package io.github.ryucho7.ticketflow;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 예매 앱과 선점 만료·결제 복구·이벤트 전송 작업을 시작한다. */
@EnableScheduling
@SpringBootApplication
public class TicketFlow {
    public static void main(String[] args) { SpringApplication.run(TicketFlow.class,args); }
}
