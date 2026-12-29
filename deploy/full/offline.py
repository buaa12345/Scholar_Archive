"""Start Archive on the 32-record Fixture before running this test."""
import json, urllib.request as net, urllib.parse as url, urllib.error
base = "http://127.0.0.1:25441/api/v1/"
def get(route,**params):
    with net.urlopen(base + route + '?' + url.urlencode(params,doseq=True), timeout=15) as res:
        obj=json.load(res)
        assert obj["code"]==0
        return obj["data"]
def search(n,**params):
    res=get("search/achievements",**params)
    assert n==res['total'],(params,n,res['total'])
    assert '_private' not in str(res) and 'hidden' not in str(res)
    return res
assert search(32,sort="citations_desc")["list"][0]["citationCount"]==32
assert search(32,sort="year_desc")["list"][0]["year"]==2025
assert search(16,q="neural",includeFacets="true")["facets"]["institutions"]==[{"key":"IX","label":"College","count":16}]
assert search(16,q="neural",includeFacets="false")["facets"] is None
assert search(16,sources=["A"],includeFacets="true")["facets"]["fields"][0]["count"]==16
assert get("stats/dashboard",sources=["A"])["paperCitationCount"]==272
assert len(search(16,q="neural networks",page=2,pageSize=10)["list"])==6
search(16,q="视觉检索")
search(32,authorName="person")
search(16,fieldBucket='F1',institutionIds=['IX'])
search(16,sources=['A'],yearTo=2024)
search(0,dataScope="SIMULATED")
search(0,types=['PROJECT'])
search(0,q='xyzmissing')
search(1,q='10.1000/test18')
search(32,q="Example text",includeFacets="false")
assert get('search/suggest',q='netw')['suggestions']
assert get("achievements/A-1")['achievementId']=='A-1'
assert get('achievements/A-1/related')['items']
timeline=get('discovery/timeline',q='neural networks')
assert timeline['total']==16 and sum(r['count'] for r in timeline['byYear'])==16
assert all(r['year']%2==0 for r in timeline['byYear'])
assert get('discovery/timeline')['total']==32
assert get('discovery/timeline',q='neural missing')['byYear']==[]
galaxy=get('discovery/galaxy',id='A-2')
assert galaxy['center']['achievementId']=='A-2' and len(galaxy['items'])==15
assert all(r['achievementId']!='A-2' for r in galaxy['items']) and '_private' not in str(galaxy)
for key in ['dashboard','overview']:
    info=get('stats/'+key)
    assert (info['achievementCount'],info['authorMentions'],info['paperCitationCount'])==(32,32,528)
    assert sum(y['count'] for y in info['byYear'])==32
    assert info['fields']['list'][0]['achievementCount']==32
assert get('stats/dashboard',sources=['A'])['achievementCount']==16
assert get('stats/hot-topics',yearFrom=2023,yearTo=2025,compareLatest='true')['currentWindow']['achievementCount']==15
assert get("fields",includeChildren="true")['list'][0]['fieldId']=='F1'
assert get("institutions",pageSize=100)['total']==1
for path,method,status in [('achievements/A-1','POST',405),('admin/accounts','GET',404),('achievements/unknown','GET',404),('search/achievements?page=1000000','GET',400),
        ('discovery/timeline?q=a&q=b','GET',400),('discovery/timeline?private=1','GET',400),
        ('discovery/galaxy?id=unknown','GET',404),('discovery/galaxy','GET',400),
        ('discovery/galaxy?id=A-2','POST',405),('discovery/timeline?q='+'z'*201,'GET',400)]:
    try:net.urlopen(net.Request(base+path,method=method));raise AssertionError(path)
    except urllib.error.HTTPError as err:assert err.code==status,(path,err.code)
print("PASS: offline search, record, ranking, statistics, filters, read-only routes")
