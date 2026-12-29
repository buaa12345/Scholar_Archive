"""Read-only release checks for the frozen server snapshot. No fixtures or writes."""
import sys, json, urllib.request, re, urllib.parse
url="http://127.0.0.1:"+str(int(sys.argv[1]))
def read(path):
    with urllib.request.urlopen(url+path,timeout=25) as r:
        assert r.status==200
        return r.read()
def api(path):
    obj=json.loads(read('/api/v1/'+path))
    assert obj['code']==0,path
    return obj['data']
h=json.loads(read('/healthz'))
assert h['records']==10643341 and h['readOnly'] and h['scope']=='FULL'
for asset in re.findall(r'(?:href|src)="(/[^"]+)"',read('/').decode()):
    assert len(read(asset))>200,asset
stats=api('stats/dashboard')
assert stats['achievementCount']==h['records']==sum(x['count'] for x in stats['byYear'])+stats['undatedCount']
assert stats['paperCitationCount']==36770503,stats['paperCitationCount']
assert sum(x['count'] for x in stats['sources'])==h['records']
results=api('search/achievements?pageSize=1&sort=citations_desc')
assert results['total']==h['records']
first=results['list'][0]
assert first['citationCount']==api('achievements/'+first['achievementId'])['paper'].get('citationCount')
print(h)
print('credits',stats['authorMentions'],'citations',stats['paperCitationCount'],'institutions',stats['institutionCount'],'sources',stats['sources'])
print('Most cited',first['achievementId'],first['citationCount'])
