package io.github.ryucho7.ticketflow;

import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.config.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.messaging.*;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.simp.stomp.*;

/** 로컬 STOMP는 좌석 갱신 신호만 전달한다. 방문 키나 예약 정보는 브로드캐스트하지 않는다. */
@Configuration
@EnableWebSocketMessageBroker
public class Live implements WebSocketMessageBrokerConfigurer {
    @Value("${ticket.origin}") String origin;
    public void registerStompEndpoints(StompEndpointRegistry registry){
        registry.addEndpoint("/live").setAllowedOrigins(origin);
    }
    public void configureMessageBroker(MessageBrokerRegistry broker){broker.enableSimpleBroker("/topic");}
    /** 외부 클라이언트가 서버를 사칭해 갱신을 발행하지 못하게 한다. */
    public void configureClientInboundChannel(ChannelRegistration channel){
        channel.interceptors(new ChannelInterceptor(){
            public Message<?> preSend(Message<?> m,MessageChannel ch){
                var h=StompHeaderAccessor.wrap(m);
                if(h.getCommand()==StompCommand.SEND)return null;
                if(h.getCommand()==StompCommand.SUBSCRIBE && !"/topic/seats".equals(h.getDestination()))return null;
                return m;
            }
        });
    }
}
