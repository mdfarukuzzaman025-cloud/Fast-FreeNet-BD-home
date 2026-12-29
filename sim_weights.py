import random, heapq
# Same closed loop, but with the relay's okRate feedback (answered: +10% toward 1; lost after 4 s: x0.9) and a
# blend of rtt skew k and the okRate^3 factor. Drops (rate limit) free the slot after 4 s.
def run(rtts, caps, k, N=16, T=120.0, seed=3, floor=0.0):
    random.seed(seed); n=len(rtts)
    ema=[400.0]*n; ok=[0.8]*n; h=[]; win=[[] for _ in range(n)]; answered=0
    def w(i):
        if k==0: return max(ok[i],0.02)**3/(1+ema[i]/1500.0)
        return max(ok[i],0.02)**3*(1000.0/(max(ema[i],20.0)))**k + floor
    def send(now):
        ws=[w(i) for i in range(n)]; s=sum(ws); x=random.random()*s; idx=n-1
        for i in range(n):
            x-=ws[i]
            if x<=0: idx=i; break
        sw=win[idx]; sw.append(now)
        while sw and sw[0]<now-1: sw.pop(0)
        if len(sw)>caps[idx]: heapq.heappush(h,(now+4.0,idx,now,True))
        else: heapq.heappush(h,(now+rtts[idx]/1000*random.uniform(0.9,1.1),idx,now,False))
    for _ in range(N): send(0.0)
    while h:
        at,idx,st,lost=heapq.heappop(h)
        if at>T: break
        if lost: ok[idx]*=0.9
        else:
            answered+=1; ema[idx]+=((at-st)*1000-ema[idx])*0.15; ok[idx]+=(1-ok[idx])*0.10
        send(at)
    return answered/T
sets={
 "62/150/150 ms, no limit":([62,150,150],[1e9]*3),
 "62/200/200 ms, no limit":([62,200,200],[1e9]*3),
 "60/120/180/300, no limit":([60,120,180,300],[1e9]*4),
 "60/120/180/300, fast limit 150 q/s":([60,120,180,300],[150,1e9,1e9,1e9]),
 "62/200/200, fast limit 200 q/s":([62,200,200],[200,1e9,1e9]),
 "62/200/200, ALL limit 250 q/s":([62,200,200],[250]*3),
}
print("%-38s %8s %8s %8s %8s"%("scenario (N=16)","current","k=1","k=2","k=3"))
for name,(r,c) in sets.items():
    print("%-38s %8.0f %8.0f %8.0f %8.0f"%(name,*(run(r,c,k) for k in (0,1,2,3))))
print()
print("with N=32 (pollLimit 32):")
for name,(r,c) in sets.items():
    print("%-38s %8.0f %8.0f %8.0f %8.0f"%(name,*(run(r,c,k,N=32) for k in (0,1,2,3))))
