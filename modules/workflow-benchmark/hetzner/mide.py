#!/usr/bin/env python3
"""mide.py <shards> <rate> <minutes> <prefix>: runs on the load server. Holds one arrival rate and prints one JSON line.
The backlog is what Kafka accepted and the engine has not finished, compared between the middle and the end of the run."""
import subprocess, sys, time, json, re, threading, os
shards, rate, minutes, prefix = sys.argv[1].split(','), int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
end = "('COMPLETED','CANCELLED','ERROR','COMPENSATED','COMPENSATION_FAILED')"
env = dict(os.environ, PGPASSWORD='eventconductor')
def sql(i, q):
    return subprocess.run(['psql','-h',f'pg-{i}','-U','eventconductor','-d','eventconductor','-Atc',q],env=env,capture_output=True,text=True,check=True).stdout.strip()
# only what the engine finished with a key of this run; ERROR can still be on its way to COMPENSATED, so it is left out while load runs
since = sql(shards[0], "select (now() at time zone 'utc') - interval '5 seconds'")   # only the rows of this run are read (idx_process_created): counting must not cost more as history grows
done_q = f"select count(*) from process_entity where business_key like '{prefix}-%' and created >= '{since}' and status in ('COMPLETED','COMPENSATED','COMPENSATION_FAILED')"
def each(q):
    out = {}
    ts = [threading.Thread(target=lambda i=i: out.__setitem__(i, sql(i, q))) for i in shards]
    [t.start() for t in ts]; [t.join() for t in ts]
    if len(out) != len(shards): raise RuntimeError('a shard did not answer')
    return out
subprocess.run(['docker','rm','-f','driver-'+prefix],capture_output=True)
d = subprocess.Popen(['docker','run','--rm','--name','driver-'+prefix,'--network','host','-v','/root/bench.jar:/app.jar:ro','eclipse-temurin:21-jre','java','-Xmx1g',
    '-Dbench.role=soak','-Dbench.workload=scale','-Dbench.shards='+','.join(shards),'-Dbench.soak.prefix='+prefix,f'-Dbench.rate={rate}',f'-Dbench.soak.minutes={minutes}',
    '-Dbench.jdbc.url=jdbc:postgresql://pg-{shard}:5432/eventconductor','-Dbench.kafka.brokers=kafka-0:9092,kafka-1:9092,kafka-2:9092','-jar','/app.jar'],stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
acked, tail = [0], []
def read():
    for l in d.stdout:
        tail.append(l.rstrip()); del tail[:-15]
        m = re.search(r' acked=(\d+)', l)
        if m: acked[0] = int(m[1])
threading.Thread(target=read,daemon=True).start()
while acked[0] == 0:
    if d.poll() is not None: sys.exit('driver ended early:\n' + '\n'.join(tail))
    time.sleep(.2)
t0, samples = time.time(), []
while d.poll() is None:
    t, a = time.time() - t0, acked[0]; per = each(done_q)
    samples.append((t, a, sum(map(int, per.values())))); time.sleep(3)
total = minutes * 60
def avg(lo, hi, f):
    v = [f(s) for s in samples if lo <= s[0]/total < hi]; return sum(v)/len(v) if v else float('nan')
early, late = avg(.4,.6,lambda s:s[1]-s[2]), avg(.8,1.01,lambda s:s[1]-s[2]); growth = (late-early)/(total*.4)
half = [s for s in samples if s[0] >= total*.4]
sent = (half[-1][1]-half[0][1])/(half[-1][0]-half[0][0]); finished = (half[-1][2]-half[0][2])/(half[-1][0]-half[0][0])
r = dict(shards=len(shards), rate=rate, minutes=minutes, prefix=prefix, sent=round(sent,1), finished=round(finished,1), backlogEarly=round(early), backlogLate=round(late),
         growthPct=round(100*growth/rate,2))
drain, limit = time.time(), time.time()+1200
live = f"select (select count(*) from process_entity where status not in {end})+(select count(*) from outbox_message_entity where status<>'Sent')"
while True:
    # fully drained: nothing live, everything accepted is there, twice in a row
    here = sum(int(x) for x in each(f"select count(*) from process_entity where business_key like '{prefix}-%'").values())
    if sum(int(x) for x in each(live).values()) == 0 and here >= acked[0]:
        time.sleep(3)
        if sum(int(x) for x in each(live).values()) == 0: break
    if time.time() > limit: r['drain'] = 'TIMED OUT'; break
    time.sleep(3)
r['accepted'] = acked[0]; r['present'] = here; r['drainSeconds'] = round(time.time()-drain,1)
p = each(f"select coalesce(round(percentile_cont(0.5) within group (order by x)),0)||' '||coalesce(round(percentile_cont(0.95) within group (order by x)),0) from (select extract(epoch from finished-created)*1000 x from process_entity where business_key like '{prefix}-linear-%' and finished is not null) q")
r['linearMsP50'] = max(int(x.split()[0]) for x in p.values()); r['linearMsP95'] = max(int(x.split()[1]) for x in p.values())
# a transition is one step advanced by the engine (START and END included, children included); steps skipped or cancelled and the
# group row of a compensation do not count, and a retry is not counted twice, so this is a floor
# sustained: the backlog grows by under 1 % of the arrivals (3 % in a one-minute probe, which is noisier), the load was really sent, and
# 95 % of the simple processes still finish within 10 s in every shard. The same rule for every point of every curve
r['sustained'] = bool(growth < rate*(.01 if minutes >= 10 else .03) and sent > rate*.97 and r['linearMsP95'] < 10000)
steps = each(f"""with run as (select id from process_entity where business_key like '{prefix}-%' union select c.id from process_entity c
  join step_execution_entity se on se.id=c.parent_step_execution_id join process_entity p on p.id=se.process_id where p.business_key like '{prefix}-%')
  select count(*) from step_execution_entity s join run on run.id=s.process_id where s.status in ('COMPLETED','ERROR','TIMEOUT')
  and not exists (select 1 from step_execution_entity u where u.process_id=s.process_id and u.parent_execution_id=s.id)""")
r['transitions'] = sum(map(int, steps.values())); r['transitionsPerProcess'] = round(r['transitions']/max(1,here),2)
r['transitionsPerSecond'] = round(r['finished']*r['transitions']/max(1,here))
print(json.dumps(r))
