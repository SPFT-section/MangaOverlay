"""Prototype ของ estimateAngleDeg: glyph boxes จำลอง -> มุมที่ประมาณ
รัน: python3 tools/angle_proto.py"""
import math, random, statistics

def estimate(glyphs, maxH):
    # ใช้เฉพาะเพื่อนบ้านขวาที่ใกล้ที่สุดของแต่ละตัว (เพื่อนบ้านบรรทัดเดียวกันเกือบทุกครั้ง)
    gs = sorted(glyphs)
    slopes = []
    for i, a in enumerate(gs):
        cands = []
        for b in gs[i+1:]:
            dx = b[0]-a[0]; dy = b[1]-a[1]
            if dx > 3*maxH: break
            if dx <= 0.25*maxH: continue
            if max(a[3],b[3]) > min(a[3],b[3])*2.5: continue
            cands.append((dx*dx+dy*dy, dx, dy))
        if cands:
            cands.sort()
            _, dx, dy = cands[0]
            if abs(dy) <= 1.1*maxH:
                slopes.append(dy/dx)
    if len(slopes) < 8: return 0.0, len(slopes), 99.0
    med = statistics.median(slopes)
    mad = statistics.median([abs(s-med) for s in slopes])
    ang = math.degrees(math.atan(med))
    mad_deg = math.degrees(math.atan(med+mad)-math.atan(med))
    if abs(ang) < 4 or mad_deg > 3.5: return 0.0, len(slopes), mad_deg
    return ang, len(slopes), mad_deg

def make_lines(angle_deg, nlines=3, per=14, gw=14, gh=22, gap=6, linegap=14, seed=1):
    random.seed(seed)
    th = math.radians(angle_deg)
    out=[]
    for li in range(nlines):
        # จุดเริ่มบรรทัดในเฟรมหมุน
        u0, v0 = 30.0, 40.0 + li*(gh+linegap)
        u = u0
        for k in range(per):
            wob = random.uniform(-1.5,1.5)
            cx = u*math.cos(th) - (v0+wob)*math.sin(th) + 100
            cy = u*math.sin(th) + (v0+wob)*math.cos(th)
            out.append((cx, cy, gw, gh))
            u += gw + gap + random.uniform(0,4)
    return out

for ang,seed in [(0,1),(-25,2),(25,3),(0,4)]:
    g = make_lines(ang, seed=seed)
    maxH = 30
    est, npairs, mad = estimate(g, maxH)
    print(f"true={ang:>4} est={est:6.2f} pairs={npairs} mad_deg={mad:.2f} -> {'OK' if abs(est-ang)<2 else 'FAIL'}")

# ผสม: บรรทัดแนวนอน 2 บรรทัด + แผงเอียง -25 แยก cluster ห่างกันมาก -> global จะเพี้ยน (เหตุผลของ per-cluster)
g = make_lines(0, nlines=2, seed=5) + [(x+500, y+400, w,h) for x,y,w,h in make_lines(-25, nlines=2, seed=6)]
est, npairs, mad = estimate(g, 30)
print(f"mixed-global est={est:.2f} pairs={npairs} mad={mad:.2f} (global ใช้ไม่ได้ ต้องแยก cluster ก่อน)")
