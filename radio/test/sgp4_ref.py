"""Reference positions for companion/core's OrbitTest (python sgp4, WGS-72)."""
from sgp4.api import Satrec, WGS72
T = [("1 25544U 98067A   26357.96178094  .00004904  00000+0  93929-4 0  9999",
      "2 25544  51.6328  80.8067 0006726 160.5949 199.5297 15.49970573601178"),
     ("1 00005U 58002B   00179.78495062  .00000023  00000-0  28098-4 0  4753",
      "2 00005  34.2682 348.7242 1859667 331.7664  19.3264 10.82419157413667")]
for a, b in T:
    s = Satrec.twoline2rv(a, b, WGS72)
    ep = (s.jdsatepoch - 2440587.5 + s.jdsatepochF) * 86400000
    for m in (-720, 0, 17, 360, 1440, 4320, 10080):
        e, r, v = s.sgp4_tsince(m)
        assert e == 0
        print(";".join([a, b, "%.6f" % (ep + m * 60000)] + ["%.9f" % x for x in (*r, *v)]))
