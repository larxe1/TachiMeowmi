import numpy as np, potrace, sys
from PIL import Image
S=2
def load():
    im=Image.open('icon_src.png').convert('RGB'); W=im.size[0]
    big=im.resize((W*S,W*S),Image.LANCZOS)
    a=np.asarray(big).astype(float)
    lum=0.299*a[...,0]+0.587*a[...,1]+0.114*a[...,2]
    yy,xx=np.mgrid[0:W*S,0:W*S]
    d=np.hypot(xx-511.5*S,yy-511.5*S)
    return a,lum,d
def trace(mask,turd=8,alphamax=1.0,opt=0.4,scale=1.0/S,prec=2):
    bm=potrace.Bitmap(~mask)
    pl=bm.trace(turdsize=turd,turnpolicy=potrace.POTRACE_TURNPOLICY_MINORITY,alphamax=alphamax,opticurve=True,opttolerance=opt)
    out=[]
    f=lambda p:f"{round(p.x*scale,prec):g},{round(p.y*scale,prec):g}"
    for curve in pl:
        s="M"+f(curve.start_point)
        for seg in curve.segments:
            if seg.is_corner: s+="L"+f(seg.c)+"L"+f(seg.end_point)
            else: s+="C"+f(seg.c1)+" "+f(seg.c2)+" "+f(seg.end_point)
        out.append(s+"Z")
    return out
if __name__=="__main__":
    a,lum,d=load()
    cat=(lum<118)&(d<296*S)
    paths=trace(cat)
    print(len(paths),'subpaths', sum(len(p) for p in paths),'chars')
    open('cat_paths.txt','w').write("\n".join(paths))
    svg=f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024" width="1024" height="1024">
<rect width="1024" height="1024" fill="#2D81C2"/>
<circle cx="512" cy="512" r="374" fill="#D32426"/><circle cx="512" cy="512" r="300" fill="#fff"/>
<path fill="#000" fill-rule="nonzero" d="{' '.join(paths)}"/></svg>'''
    open('cat_trace.svg','w').write(svg)
    import cairosvg; cairosvg.svg2png(bytestring=svg.encode(),write_to='cat_trace.png',output_width=1024)
    # side by side
    A=Image.open('icon_src.png').convert('RGB'); B=Image.open('cat_trace.png').convert('RGB')
    c=Image.new('RGB',(1060,580)); c.paste(A.crop((250,220,780,800)),(0,0)); c.paste(B.crop((250,220,780,800)),(530,0)); c.save('cmp.png')
