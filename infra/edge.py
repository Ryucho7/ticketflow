"""체험 API만 중계한다. 결제 정보·인증 원문·SSM 주소는 로그와 URL에 남기지 않는다."""
import http.client, json, os, re
from urllib.parse import urlencode

def result(status, payload):
    return {'statusCode':status,'headers':{'content-type':'application/json','cache-control':'no-store'},
            'body':json.dumps(payload,ensure_ascii=False)}

def unique(items):
    if len(items)!=len(dict(items)):
        raise ValueError()
    return dict(items)

def handler(event,context):
    # 정해진 메서드와 경로만 허용한다. 주문은 실패해도 중계기가 다시 보내지 않는다.
    h=event.get('headers',{})
    key=h.get('x-visit','')
    if h.get('origin')!='https://ryucho7.github.io' or not re.fullmatch('[0-9a-f]{64}',key):
        return result(403,{})
    method=event['requestContext']['http']['method']
    path=event['rawPath']
    query=event.get('queryStringParameters') or {}
    body=event.get('body') or ''
    if event.get('isBase64Encoded') or len(body)>350:
        return result(400,{})
    try:
        if method=='GET' and not body:
            if path=='/api/shows' and set(query)<={'search'} and len(query.get('search',''))<=36:
                pass
            elif path=='/api/seats' and set(query)=={'show'}:
                pass
            elif path!='/api/mine' or query:
                raise ValueError()
            if query:
                path+='?'+urlencode(query)
        elif method=='POST' and not query and h.get('content-type','').split(';')[0]=='application/json':
            data=json.loads(body,object_pairs_hook=unique)
            fields={'/api/enter':{'show'},'/api/hold':{'show','id','seats'},
                    '/api/pay':{'id','decline'},'/api/cancel':{'id'}}
            if not isinstance(data,dict) or set(data)!=fields[path]:
                raise ValueError()
            if 'decline' in data and type(data['decline'])!=bool:
                raise ValueError()
            if 'id' in data and not re.fullmatch('[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}',data['id']):
                raise ValueError()
            if 'seats' in data and (not isinstance(data['seats'],list) or not all(re.fullmatch('[A-F][1-8]',x) for x in data['seats'])):
                raise ValueError()
        else:
            raise ValueError()
    except (ValueError,KeyError,TypeError,RecursionError):
        return result(400,{})
    conn=http.client.HTTPConnection(os.environ['HOST'],18280,timeout=6)
    try:
        conn.request(method,path,body.encode(),{'X-Visit':key,'Content-Type':'application/json'})
        reply=conn.getresponse()
        if reply.status!=200:
            return result(reply.status if reply.status in (400,403,404,409,429) else 503,{})
        return result(200,json.loads(reply.read(60000)))
    except (OSError,ValueError,http.client.HTTPException):
        return result(503,{})
    finally:
        conn.close()
