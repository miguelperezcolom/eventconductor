#!/usr/bin/env python3
"""graficas.py <results folder> <output folder>: the charts and the data table of the docs, from the .jsonl/.cpu files of a run."""
import json,sys,re,os
src,out=sys.argv[1:3]; os.makedirs(out,exist_ok=True)
INK,SEC,GRID='#191919','#666666','#e6e6e6'; C=['#257de0','#f47230','#00b894','#6a4ce2']
def runs(f):
    p=f'{src}/{f}.jsonl'; return [json.loads(l) for l in open(p)] if os.path.exists(p) else []
def held(*fs):
    h=[(f,r) for f in fs for r in runs(f) if r['minutes']>=10]
    ok=[(f,r) for f,r in h if (r['backlogLate']-r['backlogEarly'])/(r['minutes']*24)<r['rate']*.01 and r['linearMsP95']<10000 and r['sent']>r['rate']*.97]
    return max(ok,key=lambda x:x[1]['rate']) if ok else None
def tps(r): return round(r['finished']*r.get('transitionsPerProcess',5.56))
def cpu(f,rate,rx):
    ls=open(f'{src}/{f}.cpu').read().splitlines(); v={}
    for l in ls:
        m=re.match(rf'rate={rate} (\S+) busy=(\d+)%',l)
        if m and re.fullmatch(rx,m[1]): v[m[1]]=int(m[2])       # the last one of a rate is the 10-minute hold
    return sum(v.values())/len(v) if v else 0
class Svg:
    W,H,L,R,T,B=720,400,70,120,64,52
    def __init__(s,title,sub,alt): s.p=[]; s.title,s.sub,s.alt=title,sub,alt
    def axes(s,xs,xmax,ymax,step,xl,fmt=lambda v:f'{v:,.0f}',log=None):
        s.X=lambda v:s.L+(s.W-s.L-s.R)*v/xmax; s.Y=lambda v:s.H-s.B-(s.H-s.T-s.B)*v/ymax; v=0
        while v<=ymax+1e-9:
            s.p.append(f'<line x1="{s.L}" x2="{s.W-s.R}" y1="{s.Y(v):.1f}" y2="{s.Y(v):.1f}" stroke="{GRID}"/>'); s.t(s.L-8,s.Y(v)+4,fmt(v),'end',SEC); v+=step
        for x,l in xs: s.t(s.X(x),s.H-s.B+18,l,'middle',SEC)
        s.t((s.L+s.W-s.R)/2,s.H-12,xl,'middle',SEC)
    def t(s,x,y,txt,a='start',c=INK,w=400,z=12): s.p.append(f'<text x="{x:.1f}" y="{y:.1f}" text-anchor="{a}" fill="{c}" font-size="{z}" font-weight="{w}">{txt}</text>')
    def line(s,pts,c): s.p.append(f'<polyline fill="none" stroke="{c}" stroke-width="2" stroke-linejoin="round" stroke-linecap="round" points="{" ".join(f"{s.X(x):.1f},{s.Y(y):.1f}" for x,y in pts)}"/>'); [s.p.append(f'<circle cx="{s.X(x):.1f}" cy="{s.Y(y):.1f}" r="5" fill="{c}" stroke="#fff" stroke-width="2"/>') for x,y in pts]
    def ref(s,x1,y1,x2,y2): s.p.append(f'<line x1="{s.X(x1):.1f}" y1="{s.Y(y1):.1f}" x2="{s.X(x2):.1f}" y2="{s.Y(y2):.1f}" stroke="{SEC}" stroke-width="1.5" stroke-dasharray="6 4"/>')
    def save(s,n):
        open(f'{out}/{n}.svg','w').write(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {s.W} {s.H}" role="img" aria-label="{s.alt}" font-family="system-ui,-apple-system,Segoe UI,Helvetica,Arial,sans-serif"><rect width="{s.W}" height="{s.H}" rx="8" fill="#fff"/><text x="20" y="28" font-size="16" font-weight="600" fill="{INK}">{s.title}</text><text x="20" y="47" font-size="12" fill="{SEC}">{s.sub}</text>{"".join(s.p)}</svg>')
def nice(m):
    for st in (50,100,200,250,500,1000,2000,2500,5000):
        if m/st<=6: return st,st*(int(m/st)+1)
sh=[(k,held('s8' if k==8 else f's{k}d')) for k in (1,2,4,8)]; sh=[(k,h) for k,h in sh if h]
one=tps(sh[0][1][1]); st,ym=nice(max(8*one,*[tps(h[1]) for _,h in sh]))
g=Svg('Throughput grows with the number of shards','Transitions per second held for 10 minutes. Each shard: one 4-core database and two 4-core engine nodes','Line chart of transitions per second against shards')
g.axes([(k,str(k)) for k in (1,2,4,8)],8.4,ym,st,'shards'); g.ref(0,0,8,8*one); g.line([(k,tps(h[1])) for k,h in sh],C[0])
g.t(g.X(6)-10,g.Y(6*one)-8,'perfect growth','end',SEC)
for k,h in sh[:-1]: g.t(g.X(k)+4,g.Y(tps(h[1]))+20,f'{tps(h[1]):,}','start',INK,600)
k,h=sh[-1]; g.t(g.X(k)+12,g.Y(tps(h[1]))+16,f'{tps(h[1]):,}','start',INK,600,14); g.save('scaling-shards')
nd=[(n,held(*f)) for n,f in ((1,['n1']),(2,['n2']),(4,['m4']),(8,['m8']))]; nd=[(n,h) for n,h in nd if h]
if len(nd)>1:
    st,ym=nice(max(tps(h[1]) for _,h in nd)); g=Svg('More nodes on one database: useful until the database is full','Transitions per second held for 10 minutes. One 4-core database, 4-core engine nodes','Column chart of transitions per second against engine nodes of one shard')
    g.axes([(i+.5,str(n)) for i,(n,_) in enumerate(nd)],len(nd),ym,st,'engine nodes in one shard')
    for i,(n,h) in enumerate(nd):
        x,y,b=g.X(i+.5),g.Y(tps(h[1])),g.Y(0); g.p.append(f'<path d="M{x-12:.1f} {b:.1f}V{y+4:.1f}q0-4 4-4h16q4 0 4 4V{b:.1f}z" fill="{C[0]}"/>'); g.t(x,y-8,f'{tps(h[1]):,}','middle',INK,600)
    g.save('scaling-nodes')
f=sh[0][1][0]; pr=sorted({r['rate']:r for r in runs('s1d') if r['minutes']==1 and r['sustained']}.values(),key=lambda r:r['rate'])
if pr:
    m=max(r['linearMsP95'] for r in pr)/1000; ym=int(m)+1; g=Svg('How long a simple process takes as one shard fills up','Seconds from start to finish of a three-task process, one-minute runs, one shard','Line chart of process duration against arrival rate')
    top=max(r['rate'] for r in pr); g.axes([(tps(r),f'{tps(r):,}') for r in pr if r is pr[0] or r is pr[-1] or r['rate'] in (112,)],top*5.56*1.04,ym,1 if ym<7 else 2,'transitions per second',lambda v:f'{v:g} s')
    for key,c,l in (('linearMsP50',C[0],'typical (p50)'),('linearMsP95',C[1],'95 % are faster')):
        g.line([(tps(r),r[key]/1000) for r in pr],c); g.t(g.X(tps(pr[-1]))+12,g.Y(pr[-1][key]/1000)+4,l)
    g.save('scaling-latency')
g=Svg('What fills up: the databases of the shards','Average CPU use during the 10-minute run','Line chart of CPU use by component against shards'); g.axes([(k,str(k)) for k in (1,2,4,8)],8.4,100,25,'shards',lambda v:f'{v:g} %')
ends=[]
for (l,rx),c in zip((('shard databases','pg-[0-7]'),('engine nodes','s-[0-7]'),('Kafka','kafka-.'),('shared index','fleet')),C):
    pts=[]
    for k,(ff,r) in sh:
        lo,hi=(0,7) if k==8 else (4,3+k)  # 1, 2 and 4 shards ran on the machines of shards 4-7
        use={'pg-[0-7]':f'pg-[{lo}-{hi}]','s-[0-7]':f's-[{lo}-{hi}]'}.get(rx,rx); pts.append((k,cpu(ff,r['rate'],use)))
    g.line(pts,c); ends.append([g.Y(pts[-1][1])+4,l,g.X(pts[-1][0])+12])
ends.sort(); last=0
for y,l,x in ends:
    last=max(y,last+15); g.t(x,last,l)
g.save('scaling-cpu')
with open(f'{out}/table.md','w') as o:
    o.write('| Shards | Transitions/s | Processes/s | Times one shard | Efficiency | Simple process, p50 / p95 | Processes checked |\n|---|---|---|---|---|---|---|\n')
    for k,(ff,r) in sh: o.write(f"| {k} | {tps(r):,} | {r['finished']:,.0f} | {tps(r)/one:.2f}× | {100*tps(r)/one/k:.0f} % | {r['linearMsP50']/1000:.1f} s / {r['linearMsP95']/1000:.1f} s | {r['present']:,} of {r['accepted']:,} |\n")
print(open(f'{out}/table.md').read())
