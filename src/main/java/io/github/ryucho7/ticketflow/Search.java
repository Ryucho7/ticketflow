package io.github.ryucho7.ticketflow;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import com.fasterxml.jackson.databind.JsonNode;

/** 고정 공연 목록에서 검색한다. 선택적으로 Elasticsearch의 한글 부분 문자열 색인을 사용한다. */
@Service
public class Search {
    final RestClient client;
    final AtomicBoolean ready=new AtomicBoolean();
    public Search(@Value("${ticket.search}")String url){
        var f=new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(900);f.setReadTimeout(1200);
        client=url.isBlank()?null:RestClient.builder().baseUrl(url).requestFactory(f).build();
    }
    /** 동일한 공연 ID로 다시 넣어도 검색 결과 수가 증가하지 않는다. */
    @Scheduled(fixedDelay=30000,initialDelay=1000)
    public void index(){
        if(client==null||ready.get())return;
        try{
            for(var c:Concert.ALL)client.put().uri("/ticketflow/_doc/{id}?refresh=true",c.id())
                    .body(Map.of("words",grams(c.title()+" "+c.genre()))).retrieve().toBodilessEntity();
            ready.set(true);
        }catch(RuntimeException offline){ready.set(false);}
    }
    // 짧은 세 공연의 모든 부분 문자열을 명시해 한국어 형태소 플러그인 없이 자동완성한다.
    private Set<String> grams(String text){
        var terms=new HashSet<String>();
        for(int i=0;i<text.length();i++)for(int j=i+1;j<=text.length();j++)terms.add(text.substring(i,j));
        return terms;
    }
    public List<Concert> find(String term) {
        if(term.isBlank())return Concert.ALL;
        if(ready.get())try{
            var hits=client.post().uri("/ticketflow/_search").body(Map.of("query",Map.of("term",Map.of("words.keyword",term))))
                .retrieve().body(JsonNode.class).path("hits").path("hits");
            var ids=new HashSet<String>();
            hits.forEach(h->ids.add(h.path("_id").asText()));
            return Concert.ALL.stream().filter(c->ids.contains(c.id())).toList();
        }catch(RuntimeException offline){ready.set(false);}
        return Concert.ALL.stream().filter(c->(c.title()+" "+c.genre()).contains(term)).toList();
    }
}
