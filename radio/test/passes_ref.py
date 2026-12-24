"""Independent pass count and best pass for OrbitTest.passesAndDoppler."""
import math
from sgp4.api import Satrec, WGS72
s=Satrec.twoline2rv("1 25544U 98067A   26357.96178094  .00004904  00000+0  93929-4 0  9999","2 25544  51.6328  80.8067 0006726 160.5949 199.5297 15.49970573601178",WGS72)
la,lo=math.radians(50.08),math.radians(14.42); N=6378.137/math.sqrt(1-.00669438*math.sin(la)**2)
o=((N+.25)*math.cos(la)*math.cos(lo),(N+.25)*math.cos(la)*math.sin(lo),(N*(1-.00669438)+.25)*math.sin(la))
up=(math.cos(la)*math.cos(lo),math.cos(la)*math.sin(lo),math.sin(la))
n=0;prev=-1;best=-90
for k in range(0,48*3600):
    fr=s.jdsatepochF+k/86400
    _,r,_=s.sgp4(s.jdsatepoch,fr)
    g=math.radians((280.46061837+360.98564736629*(s.jdsatepoch-2451545+fr))%360)
    x=(math.cos(g)*r[0]+math.sin(g)*r[1],-math.sin(g)*r[0]+math.cos(g)*r[1],r[2])
    d=[a-b for a,b in zip(x,o)]
    el=math.degrees(math.asin(sum(a*b for a,b in zip(d,up))/math.sqrt(sum(a*a for a in d))))
    n+=prev<=0<el
    if prev<=0<el: t0=k; top=-90
    if prev>0>=el: print('%6.1f min dur %.1f max %.1f'%(t0/60,(k-t0)/60,top))
    top=max(top,el) if el>0 else -90; prev=el; best=max(best,el)
print("passes",n,"best el %.2f"%best)
