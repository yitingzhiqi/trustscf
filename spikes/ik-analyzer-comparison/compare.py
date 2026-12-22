"""Compares BM25 with cjk and with IK on the questions of a finished rag-eval run (T610). See README.md."""
import argparse
import base64
import json
import os
import re
import urllib.request
AUTH='Basic '+base64.b64encode(('elastic:'+os.environ['TESTPW']).encode()).decode()
from concurrent.futures import ThreadPoolExecutor
op=urllib.request.build_opener(urllib.request.ProxyHandler({}))
def call(u,b=None,raw=None,m=None):
    d=raw if raw is not None else (json.dumps(b).encode() if b is not None else None)
    return json.loads(op.open(urllib.request.Request(u,d,{'Content-Type':'application/x-ndjson' if raw else 'application/json',**({'Authorization':AUTH} if u.startswith(a.es) else {})},method=m)).read())
p = argparse.ArgumentParser()
p.add_argument('--knowledge', required=True, help='knowledge base URL of the evaluated instance')
p.add_argument('--es', required=True, help="that instance's Elasticsearch URL (password in TESTPW)")
p.add_argument('--ik', required=True, help='URL of a throwaway Elasticsearch with the IK plugin, security off')
p.add_argument('--run', required=True, help='rag-eval output directory with results.json and questions.json')
p.add_argument('--name', default='run', help='prefix of the indices created on --ik')
a = p.parse_args()
IK = a.ik
def norm(s):
    s=re.sub(r'\s','',s); s=re.sub(r'(?<=\d),(?=\d{3})','',s); s=re.sub(r'(?<=\d)天','日',s)
    return re.sub(r'(\d{4})年(\d{1,2})月(\d{1,2})日',lambda m:'%s-%02d-%02d'%(m[1],int(m[2]),int(m[3])),s)
def has(t,n):
    n=norm(n)
    if not(n[0].isdigit() or n[0]=='-'): return n in t
    for m in re.finditer(re.escape(n),t):
        i,b=m.start(),m.end()
        if i and re.match(r'[\d.]',t[i-1]): continue
        if i and t[i-1]=='-' and n[0]!='-' and not(i>1 and re.match(r'[\d℃%]',t[i-2])): continue
        if n[-1].isdigit() and b<len(t) and re.match(r'[\d.]',t[b]): continue
        return True
    return False
def fuse(v,k,w=1.0):
    s={};best={}
    for l,wt in((v,1.0),(k,w)):
        for i,c in enumerate(l,1): s[c]=s.get(c,0)+wt/(60+i); best[c]=min(best.get(c,99),i)
    return sorted(s,key=lambda c:(-s[c],best[c],c))
def rank(l,gold):  # position by which all evidence is seen
    r=[next((i for i,c in enumerate(l,1) if c in g),None) for g in gold]
    return None if None in r else max(r)
for name in (a.name,):
    src=[i for i in call(f'{a.es}/_cat/indices?format=json') if 'kn-chunks' in i['index']][0]['index']
    docs=call(f'{a.es}/{src}/_search',{'size':1000,'query':{'match_all':{}}})['hits']['hits']
    for an,(ia,sa) in {'cjk':('cjk','cjk'),'ikmax':('ik_max_word','ik_smart'),'iksmart':('ik_smart','ik_smart')}.items():
        try: call(f'{IK}/{name}-{an}',m='DELETE')
        except Exception: pass
        f={'type':'text','analyzer':ia,'search_analyzer':sa}
        call(f'{IK}/{name}-{an}',{'settings':{'number_of_shards':1,'number_of_replicas':0},'mappings':{'properties':{x:f for x in('text','section','title','context')}}},m='PUT')
        r=call(f'{IK}/_bulk?refresh=true',raw=''.join(json.dumps({'index':{'_index':f'{name}-{an}','_id':d['_id']}})+'\n'+json.dumps({x:d['_source'].get(x,'') for x in('text','section','title','context')})+'\n' for d in docs).encode()); assert not r['errors']
    print('==',name,'chunks',len(docs))
    results=json.load(open(f'{a.run}/results.json'))
    qs={q['id']:q for q in json.load(open(f'{a.run}/questions.json'))}
    texts={d['_id']:d['_source'] for d in docs}
    def one(r):
        q=qs[r['id']]
        if q['category'] in('FACT','REVISION'):
            ex={(e['docId'],e['version']) for e in q['expectedDocs']}
            gold=[{c for c,d in texts.items() if (d['doc_id'],d['version']) in ex and all(has(norm(d['text']),m) for m in q['matchers'])}]
        elif q['evidence']:
            gold=[{c for c,d in texts.items() if (d['doc_id'],d['version'])==(e['doc']['docId'],e['doc']['version']) and e['text'] in d['text']} for e in q['evidence']]
        else: return None
        assert all(gold),r['id']
        dbg=call(f'{a.knowledge}/api/knowledge/search',{'query':q['question'],'topK':20,'debug':True})['debug']
        v=[h['chunkId'] for h in dbg['vector']]
        o={'hard':bool(q['evidence']),'live':rank([h['chunkId'] for h in dbg['keyword']],gold),'rec':r['goldKeywordRank'],'recf':r['goldFusedRank'],'vec':rank(v,gold)}
        for an in('cjk','ikmax','iksmart'):
            k=[h['_id'] for h in call(f'{IK}/{name}-{an}/_search',{'size':30,'query':{'multi_match':{'query':q['question'],'fields':['text','section','title^0.5','context^0.5']}}})['hits']['hits']]
            o[an]=rank(k,gold); o[an+'+rrf']=rank(fuse(v,k),gold); o[an+'+rrf.3']=rank(fuse(v,k,.3),gold)
        return o
    with ThreadPoolExecutor(12) as ex: O=[o for o in ex.map(one,results) if o]
    print('control: rebuilt cjk == live',sum(o['cjk']==o['live'] for o in O),'| == recorded',sum(o['cjk']==o['rec'] for o in O),'| fused == recorded',sum(o['cjk+rrf']==o['recf'] for o in O),'of',len(O))
    for hard in(False,True):
        S=[o for o in O if o['hard']==hard]
        if not S: continue
        print('hard' if hard else 'template',len(S))
        for c in('vec','cjk','ikmax','iksmart','cjk+rrf','ikmax+rrf','iksmart+rrf','cjk+rrf.3','ikmax+rrf.3','iksmart+rrf.3'):
            print('  %-14s'%c,*['@%d %.3f'%(k,sum(bool(o[c]) and o[c]<=k for o in S)/len(S)) for k in(1,5,10,20,30)])
