import re, os, io, numpy as np, cv2
from PIL import Image
import cairosvg
from trace import load, trace
RED="#D32426"; BLUE="#2D80C1"; INK="#111318"
a,lum,d=load(); S=2
catmask=(lum<118)&(d<296*S)
P=trace(catmask,prec=1)
CAT=" ".join(P)
# identify eye holes / highlights by bbox
def bbox(p):
    n=[float(x) for x in re.findall(r'-?\d+\.?\d*',p)]; return min(n[0::2]),max(n[0::2]),min(n[1::2]),max(n[1::2])
def pick(x0,x1,y0,y1):
    r=[p for p in P if x0<=bbox(p)[0] and bbox(p)[1]<=x1 and y0<=bbox(p)[2] and bbox(p)[3]<=y1 and p is not P[0]]
    return " ".join(r)
LID_L=pick(405,468,375,445); LID_R=pick(505,580,378,447)
assert LID_L and LID_R
print('cat chars',len(CAT),'lidL',len(LID_L),'lidR',len(LID_R))

# ---- head glyph for notifications
m=catmask.astype(np.uint8)*255
H,W=m.shape; yy,xx=np.mgrid[0:H,0:W]
topm=m.copy(); topm[yy>=452*S]=0
cn,_=cv2.findContours(topm,cv2.RETR_EXTERNAL,cv2.CHAIN_APPROX_NONE)
solid=np.zeros_like(m); cv2.drawContours(solid,cn,-1,255,-1)
k=cv2.getStructuringElement(cv2.MORPH_ELLIPSE,(14*S+1,14*S+1))
solid=cv2.morphologyEx(solid,cv2.MORPH_OPEN,k)          # drop whiskers, keep ears
ell=(((xx-512*S)/(126.0*S))**2+((yy-402*S)/(100.0*S))**2)<=1
solid[ell&(yy>=395*S)]=255
cn2,hier=cv2.findContours(m,cv2.RETR_CCOMP,cv2.CHAIN_APPROX_NONE)
eyes=np.zeros_like(m)
for i,c in enumerate(cn2):
    if hier[0][i][3]!=-1:
        x,y,w,h=cv2.boundingRect(c); cxc=(x+w/2)/S; cyc=(y+h/2)/S
        if cv2.contourArea(c)>500*S*S and 380<cyc<440 and 405<cxc<580:
            cv2.drawContours(eyes,[c],-1,255,-1)
eyes=cv2.dilate(eyes,cv2.getStructuringElement(cv2.MORPH_ELLIPSE,(4*S+1,4*S+1)))   # open the eyes a touch for 24dp
headm=(solid>0)&~(eyes>0)
Image.fromarray((headm*255).astype(np.uint8)).resize((512,512)).save('head_mask.png')
HP=trace(headm,turd=40,prec=1,opt=0.6)
HEAD=" ".join(HP); hb=[bbox(p) for p in HP]
hx0=min(b[0] for b in hb); hx1=max(b[1] for b in hb); hy0=min(b[2] for b in hb); hy1=max(b[3] for b in hb)
print('head bbox',hx0,hx1,hy0,hy1,'chars',len(HEAD))

# ---- turning page poses (1024 space)
def page(A,B,C,D,bt,bb):
    # A top hinge, B bottom hinge, C top free, D bottom free; bt/bb = bulge of top/bottom edge
    def ctrl(p,q,b):
        mx1=p[0]+(q[0]-p[0])/3; my1=p[1]+(q[1]-p[1])/3-b; mx2=p[0]+2*(q[0]-p[0])/3; my2=p[1]+2*(q[1]-p[1])/3-b
        return f"{mx1:.1f},{my1:.1f} {mx2:.1f},{my2:.1f} {q[0]:.1f},{q[1]:.1f}"
    return f"M{A[0]},{A[1]}C{ctrl(A,C,bt)}L{D[0]},{D[1]}C{ctrl(D,B,-bb)}Z"
A=(419,538); B=(452,665)
PAGE0=page(A,B,(505,513),(529,647),0,0)
PAGE1=page(A,B,(446,474),(478,606),10,8)
PAGE2=page(A,B,(330,503),(360,633),0,0)

def grp(scale,tx,ty,inner,name=None):
    n=f' android:name="{name}"' if name else ''
    return f'<group{n} android:scaleX="{scale}" android:scaleY="{scale}" android:translateX="{tx}" android:translateY="{ty}">\n{inner}\n</group>'
def seal(indent="    "):
    return (f'{indent}<path android:name="ring" android:fillColor="{RED}" android:pathData="M512,138A374,374 0,1 1,511.9,138Z" />\n'
            f'{indent}<path android:name="disc" android:fillColor="#FFFFFF" android:pathData="M512,212A300,300 0,1 1,511.9,212Z" />\n'
            f'{indent}<path android:name="cat" android:fillColor="#000000" android:pathData="{CAT}" />')
HDR='<?xml version="1.0" encoding="utf-8"?>\n'
def vec(w,h,vw,vh,body,extra=''):
    return f'<vector xmlns:android="http://schemas.android.com/apk/res/android"{extra}\n    android:width="{w}dp"\n    android:height="{h}dp"\n    android:viewportWidth="{vw}"\n    android:viewportHeight="{vh}">\n{body}\n</vector>\n'
os.makedirs('out/drawable',exist_ok=True)
def T(diam,vp):  # ring outer diameter in viewport units, centered
    s=diam/748.0; t=vp/2-512*s; return round(s,5),round(t,3)
# launcher foreground: ring 60/108
s,t=T(60,108)
open('out/drawable/ic_launcher_foreground.xml','w').write(HDR+'<!-- TachiMeowmi reading cat seal, traced from icon.webp -->\n'+vec(108,108,108,108,grp(s,t,t,seal())))
mono=(f'    <path android:fillColor="#FFFFFF" android:fillType="evenOdd" android:pathData="M512,138A374,374 0,1 1,511.9,138ZM512,212A300,300 0,1 1,511.9,212Z" />\n'
      f'    <path android:fillColor="#FFFFFF" android:pathData="{CAT}" />')
open('out/drawable/ic_launcher_monochrome.xml','w').write(HDR+vec(108,108,108,108,grp(s,t,t,mono)))
# brand mark: seal fills a 48 viewport
s,t=T(48,48)
open('out/drawable/ic_meowmi_mark.xml','w').write(HDR+vec(48,48,48,48,grp(s,t,t,seal())))
# notification head glyph 24
hw=hx1-hx0; hh=hy1-hy0; sc=round(21.0/max(hw,hh),5); tx=round(12-(hx0+hw/2)*sc,3); ty=round(12-(hy0+hh/2)*sc,3)
open('out/drawable/ic_meowmi_notification.xml','w').write(HDR+vec(24,24,24,24,grp(sc,tx,ty,f'    <path android:fillColor="#FFFFFF" android:pathData="{HEAD}" />')))
# animated splash: ring 62/108 (inside the 72 visible circle)
s,t=T(62,108)
lid=lambda name,path,py: (f'    <group android:name="{name}" android:pivotY="{py}" android:scaleY="0">\n'
     f'        <path android:fillColor="#000000" android:strokeColor="#000000" android:strokeWidth="4" android:pathData="{path}" />\n    </group>')
body=seal()+'\n'+f'    <path android:name="page" android:fillColor="#FFFFFF" android:strokeColor="#000000" android:strokeWidth="6" android:strokeLineJoin="round" android:fillAlpha="0" android:strokeAlpha="0" android:pathData="{PAGE0}" />\n'+lid('lid_left',LID_L,381)+'\n'+lid('lid_right',LID_R,384)
def anim(prop,vf,vt,dur,delay,vtype='floatType',interp='@android:interpolator/fast_out_slow_in'):
    return f'                <objectAnimator android:propertyName="{prop}" android:valueFrom="{vf}" android:valueTo="{vt}" android:valueType="{vtype}" android:duration="{dur}" android:startOffset="{delay}" android:interpolator="{interp}" />'
def target(name,anims):
    return f'    <target android:name="{name}">\n        <aapt:attr name="android:animation">\n            <set android:ordering="together">\n'+"\n".join(anims)+'\n            </set>\n        </aapt:attr>\n    </target>'
blink=[anim('scaleY',0,1,70,80,interp='@android:interpolator/fast_out_linear_in'),anim('scaleY',1,0,90,170,interp='@android:interpolator/linear_out_slow_in')]
pg=[anim('fillAlpha',0,1,30,270,interp='@android:interpolator/linear'),anim('strokeAlpha',0,1,30,270,interp='@android:interpolator/linear'),
    anim('pathData',PAGE0,PAGE1,140,270,'pathType','@android:interpolator/fast_out_linear_in'),
    anim('pathData',PAGE1,PAGE2,170,410,'pathType','@android:interpolator/linear_out_slow_in'),
    anim('fillAlpha',1,0,50,570,interp='@android:interpolator/linear'),anim('strokeAlpha',1,0,50,570,interp='@android:interpolator/linear')]
avd=(HDR+'<!-- Startup: the cat blinks, then turns a page (about 0.6 s) -->\n<animated-vector xmlns:android="http://schemas.android.com/apk/res/android"\n    xmlns:aapt="http://schemas.android.com/aapt">\n    <aapt:attr name="android:drawable">\n'
     + vec(108,108,108,108,grp(s,t,t,body)) + '    </aapt:attr>\n' + target('lid_left',blink)+'\n'+target('lid_right',blink)+'\n'+target('page',pg)+'\n</animated-vector>\n')
open('out/drawable/avd_meowmi_splash.xml','w').write(avd)

# ---- SVG masters + rasters
def svg_seal(extra=''):
    return f'<circle cx="512" cy="512" r="374" fill="{RED}"/><circle cx="512" cy="512" r="300" fill="#fff"/><path fill="#000" d="{CAT}"/>{extra}'
def svg_tile(ring_frac=0.86,radius=0.22,square=False):
    sc=ring_frac*1024/748; tr=512-512*sc
    bg=f'<rect width="1024" height="1024" fill="{BLUE}"/>' if square else f'<rect width="1024" height="1024" rx="{radius*1024}" fill="{BLUE}"/>'
    return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024">{bg}<g transform="translate({tr} {tr}) scale({sc})">{svg_seal()}</g></svg>'
def png(svg,size,path):
    os.makedirs(os.path.dirname(path),exist_ok=True); cairosvg.svg2png(bytestring=svg.encode(),write_to=path,output_width=size,output_height=size)
tile=svg_tile(); open('out/icon-tile.svg','w').write(tile)
adaptive_sq=svg_tile(ring_frac=60/72.0,square=True)      # what a square launcher mask shows
adaptive_round=f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024"><circle cx="512" cy="512" r="512" fill="{BLUE}"/><g transform="translate({512-512*(60/72*1024/748)} {512-512*(60/72*1024/748)}) scale({60/72*1024/748})">{svg_seal()}</g></svg>'
for dens,px in dict(mdpi=48,hdpi=72,xhdpi=96,xxhdpi=144,xxxhdpi=192).items():
    png(svg_tile(ring_frac=60/72.0,radius=0.18),px,f'out/mipmap-{dens}/ic_launcher.png'); png(adaptive_round,px,f'out/mipmap-{dens}/ic_launcher_round.png')
for sz in (32,192,512): png(tile,sz,f'out/desktop-icons/icon-{sz}.png')
png(tile,512,'out/logo.png'); png(tile,512,'out/fastlane-icon.png'); png(tile,256,'out/win-256.png')
ims=[]
for sz in (16,24,32,48,64,256):
    b=io.BytesIO(); cairosvg.svg2png(bytestring=svg_tile(ring_frac=0.92 if sz<=32 else 0.86,radius=0.2).encode(),write_to=b,output_width=sz,output_height=sz); ims.append(Image.open(b).convert('RGBA'))
ims[-1].save('out/desktop-icons/favicon.ico',format='ICO',sizes=[(16,16),(24,24),(32,32),(48,48),(64,64),(256,256)],append_images=ims[:-1])
ims[-1].save('out/tachimeowmi.ico',format='ICO',sizes=[(16,16),(24,24),(32,32),(48,48),(64,64),(256,256)],append_images=ims[:-1])
# preview sheet incl. animation frames
def frame(lid,pagepath,palpha):
    extra=''
    if pagepath: extra+=f'<path d="{pagepath}" fill="#fff" stroke="#000" stroke-width="6" stroke-linejoin="round" opacity="{palpha}"/>'
    if lid>0:
        for pth,py in ((LID_L,381),(LID_R,384)):
            extra+=f'<g transform="translate(0 {py}) scale(1 {lid}) translate(0 {-py})"><path d="{pth}" fill="#000" stroke="#000" stroke-width="4"/></g>'
    sc=62/72*1024/748; tr=512-512*sc
    return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024"><rect width="1024" height="1024" fill="{INK}"/><g transform="translate({tr} {tr}) scale({sc})">{svg_seal(extra)}</g></svg>'
fr=[frame(0,None,0),frame(0.6,None,0),frame(1,None,0),frame(0,PAGE0,1),frame(0,PAGE1,1),frame(0,PAGE2,1)]
sheet=Image.new('RGB',(6*300,300),(30,30,30))
for i,f in enumerate(fr):
    b=io.BytesIO(); cairosvg.svg2png(bytestring=f.encode(),write_to=b,output_width=300,output_height=300); sheet.paste(Image.open(b).convert('RGB'),(i*300,0))
sheet.save('frames.png')
# small sizes sheet
sh=Image.new('RGB',(900,300),(40,44,52)); x=10
for sz in (16,24,32,48,64):
    im=[i for i in ims if i.size[0]==sz][0]; big=im.resize((sz*3,sz*3),Image.NEAREST); sh.paste(im,(x,10),im); sh.paste(big,(x,90),big); x+=sz*3+20
b=io.BytesIO(); cairosvg.svg2png(bytestring=f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{hx0-20} {hy0-20} {hw+40} {hh+40}"><path fill="#fff" d="{HEAD}"/></svg>'.encode(),write_to=b,output_width=200,output_height=200)
hd=Image.open(b).convert('RGBA'); sh.paste(hd,(650,10),hd); h24=hd.resize((24,24),Image.LANCZOS); sh.paste(h24,(650,230),h24); h48=hd.resize((48,48),Image.LANCZOS); sh.paste(h48,(700,230),h48)
sh.save('small.png')
print('done', {f:os.path.getsize('out/drawable/'+f) for f in os.listdir('out/drawable')})
