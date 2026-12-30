package io.github.ryucho7.ticketflow;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.time.*;
import org.redisson.Redisson;
import org.redisson.api.*;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;
import jakarta.annotation.PreDestroy;

/** 공연별 대기 순번과 입장 기간을 한 번에 결정한다. 모든 키는 실습 Redis에만 존재한다. */
@Component
public class Gate {
    final RedissonClient redis;
    private final int slots;
    public Gate(@Value("${ticket.redis}") String url,@Value("${ticket.slots}") int slots) {
        Config c=new Config();
        c.setThreads(2).setNettyThreads(2);
        c.useSingleServer().setAddress(url).setConnectionPoolSize(12).setConnectionMinimumIdleSize(2)
                .setSubscriptionConnectionMinimumIdleSize(1).setRetryAttempts(0).setTimeout(1800);
        redis=Redisson.create(c);
        this.slots=slots;
    }
    @PreDestroy public void stop(){redis.shutdown();}
    // 대기 순번은 첫 도착 시 한 번만 발급한다. 90초 동안 이탈한 대기자와 입장권을 함께 정리한다.
    private static final String QUEUE="""
        local now=tonumber(redis.call('TIME')[1])
        local who=ARGV[1]
        local slots=tonumber(ARGV[2])
        redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',now)
        for _,v in ipairs(redis.call('ZRANGEBYSCORE',KEYS[3],'-inf',now)) do
          redis.call('ZREM',KEYS[2],v)
          redis.call('ZREM',KEYS[3],v)
        end
        if redis.call('ZSCORE',KEYS[1],who) then return 0 end
        if not redis.call('ZSCORE',KEYS[2],who) then
          if redis.call('ZCARD',KEYS[2])>=10000 then return -1 end
          redis.call('ZADD',KEYS[2],redis.call('INCR',KEYS[4]),who)
        end
        redis.call('ZADD',KEYS[3],now+90,who)
        local free=slots-redis.call('ZCARD',KEYS[1])
        if free>0 then
          for _,v in ipairs(redis.call('ZRANGE',KEYS[2],0,free-1)) do
            redis.call('ZREM',KEYS[2],v)
            redis.call('ZREM',KEYS[3],v)
            redis.call('ZADD',KEYS[1],now+60,v)
          end
        end
        for i=1,4 do redis.call('EXPIRE',KEYS[i],180) end
        local rank=redis.call('ZRANK',KEYS[2],who)
        if rank then return rank+1 end
        return 0
        """;
    /** 0이면 입장 가능하다. 사용자가 보내는 순번은 신뢰하지 않는다. */
    public long enter(String owner,String show) {
        String key="tf:{"+show+"}:";
        Long rank=redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE,QUEUE,RScript.ReturnType.INTEGER,
                List.of(key+"pass",key+"line",key+"expiry",key+"serial"),owner,String.valueOf(slots));
        if(rank<0)throw new ResponseStatusException(TOO_MANY_REQUESTS);
        return rank;
    }
    /** 정렬된 좌석 이름 순으로 잠그고 DB 트랜잭션이 끝난 다음에만 해제한다. */
    public Booking.Ticket hold(Reservations service,String owner,UUID id,Concert show,List<String> labels) {
        if(enter(owner,show.id())!=0)throw new ResponseStatusException(TOO_MANY_REQUESTS);
        var locks=new ArrayList<RLock>();
        try {
            for(String label:labels){
                RLock lock=redis.getLock("tf:lock:"+show.id()+":"+label);
                if(!lock.tryLock(300,8000,TimeUnit.MILLISECONDS))throw new ResponseStatusException(CONFLICT);
                locks.add(lock);
            }
            var ticket=service.hold(owner,id,show,labels);
            // 키의 TTL은 선점 확인용이다. 만료와 재시작의 최종 기준은 DB의 절대시각이다.
            Duration ttl=Duration.between(Instant.now(),ticket.expires());
            if(ticket.state().equals("HELD")&&ttl.isPositive())
                redis.getBucket("tf:hold:"+id,StringCodec.INSTANCE).set("HELD",ttl);
            return ticket;
        } catch(InterruptedException e){
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        } finally {
            Collections.reverse(locks);
            for(var lock:locks)if(lock.isHeldByCurrentThread())lock.unlock();
        }
    }
}
