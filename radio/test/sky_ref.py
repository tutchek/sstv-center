"""Reference for SkyTest.kt from Skyfield (pip install skyfield; downloads de421.bsp to the folder given).
python sky_ref.py FOLDER"""
import sys
from skyfield.api import EarthSatellite, Loader, Star, wgs84
load = Loader(sys.argv[1]); ts = load.timescale(); eph = load("de421.bsp")
sat = EarthSatellite("1 25544U 98067A   26357.96178094  .00004904  00000+0  93929-4 0  9999", "2 25544  51.6328  80.8067 0006726 160.5949 199.5297 15.49970573601178", "ISS", ts)
site = wgs84.latlon(50.0, 15.0); here = eph["earth"] + site
stars = [("Vega", 279.23, 38.78), ("Sirius", 101.29, -16.72), ("Polaris", 37.95, 89.26)]
T0 = 1798113600  # 2026-12-24 12:00 UTC
from datetime import datetime, timezone
at = lambda s: ts.from_datetime(datetime.fromtimestamp(s, timezone.utc))
for h in range(0, 48, 7):
    t = at(T0 + h * 3600); row = [T0 + h * 3600]
    for n, ra, de in stars:
        alt, az, _ = here.at(t).observe(Star(ra_hours=ra / 15, dec_degrees=de)).apparent().altaz(); row += [round(az.degrees, 3), round(alt.degrees, 3)]
    alt, az, _ = here.at(t).observe(eph["sun"]).apparent().altaz(); row += [round(az.degrees, 3), round(alt.degrees, 3)]
    print(*row)
# seconds after T0 at which the ISS goes into or out of the shadow
prev = None; out = []
for s in range(0, 6 * 3600, 5):
    v = bool(sat.at(at(T0 + s)).is_sunlit(eph))
    if prev is not None and v != prev: out.append(f"{s}{'+' if v else '-'}")
    prev = v
print("shadow", *out)
