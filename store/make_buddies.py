"""Cuts store/stiffles.png and store/larry.png into cardboard puppet pieces for the app.
Run: python3 store/make_buddies.py  (needs numpy, opencv-python, pillow). Prints the piece table for BuddyView.kt."""
import numpy as np, cv2, json, math, sys
from PIL import Image, ImageDraw, ImageFilter
import os
HERE=os.path.dirname(os.path.abspath(__file__))
OUT=os.path.join(HERE,"..","app","src","main","res","drawable-nodpi")+"/"
CHARS={
 "stiffles":{
  "src":os.path.join(HERE,"stiffles.png"),
  # name: (polygon, pivot, parent-ish joint radius); order = draw order
  "parts":[
   ("legs_back",[(0,470),(110,440),(215,470),(225,530),(100,643),(0,643)],(160,480)),
   ("tail",[(55,280),(145,280),(150,360),(115,400),(55,400)],(125,375)),
   ("body",None,(260,380)),
   ("legs_front",[(350,455),(470,425),(505,530),(415,605),(350,605)],(455,455)),
   ("head",[(190,0),(662,0),(662,540),(540,540),(470,480),(440,400),(428,300),(405,240),(340,232),(328,178),(190,178)],(425,330)),
   ("bell",[(228,128),(334,128),(334,230),(228,230)],(300,130)),
  ],
  "cutout":{"head":["bell"]},
 },
 "larry":{
  "src":os.path.join(HERE,"larry.png"),
  "parts":[
   ("legs_back",[(515,735),(720,735),(720,950),(515,950)],(545,850)),
   ("tail",[(5,795),(165,795),(175,965),(5,965)],(150,865)),
   ("scarf",[(0,365),(395,365),(478,395),(482,475),(400,475),(330,495),(0,565)],(432,435)),
   ("body",None,(420,650)),
   ("legs_front",[(690,370),(1034,265),(1034,570),(800,705),(640,725),(598,560),(655,450)],(675,520)),
   ("head",[(330,0),(885,0),(885,372),(700,368),(625,392),(350,355),(350,290),(468,282),(478,205),(330,172)],(605,355)),
  ],
  "cutout":{},
 },
}
SCALE_TO=380   # final max dimension of the whole character
def mask_poly(size,poly):
    m=Image.new("L",size,0); ImageDraw.Draw(m).polygon(poly,fill=255); return np.array(m)>0
def cardboard(rgba,edge):
    a=rgba[...,3]>40
    k=cv2.getStructuringElement(cv2.MORPH_ELLIPSE,(2*edge+1,2*edge+1))
    big=cv2.dilate(a.astype(np.uint8),k)>0
    rim=cv2.dilate(a.astype(np.uint8),cv2.getStructuringElement(cv2.MORPH_ELLIPSE,(2*(edge-3)+1,)*2))>0
    h,w=a.shape; rng=np.random.default_rng(7)
    grain=rng.normal(0,9,(h,w))
    lines=(np.sin(np.arange(w)[None,:]*0.9)*6)        # corrugation streaks
    base=np.stack([196+grain+lines,160+grain+lines,108+grain*0.8+lines],-1)
    dark=np.array([128,96,58])
    out=np.zeros((h,w,4),np.float32)
    out[big,:3]=np.where(rim[big][:,None],base[big],dark)
    out[big,3]=255
    # torn/fuzzy outer edge: soften alpha a touch
    al=cv2.GaussianBlur(out[...,3],(3,3),0)
    out[...,3]=al
    # paste the art on top, with a faint print grain
    src=rgba.astype(np.float32); aa=src[...,3:4]/255
    art=src[...,:3]*(1+grain[...,None]*0.004)
    out[...,:3]=out[...,:3]*(1-aa)+art*aa
    out[...,3]=np.maximum(out[...,3],src[...,3])
    return np.clip(out,0,255).astype(np.uint8)
manifest={}
for name,c in CHARS.items():
    im=Image.open(c["src"]).convert("RGBA"); W,H=im.size
    s=SCALE_TO/max(W,H); PAD=12
    arr=np.array(im); alpha=arr[...,3]>20
    polys={p[0]:(mask_poly((W,H),p[1]) if p[1] else None) for p in c["parts"]}
    for k,v in c["cutout"].items():
        for o in v: polys[k]&=~polys[o]
    owned=np.zeros((H,W),bool)
    for k,m in polys.items():
        if m is not None: owned|=m
    # body: everything not in another piece, plus discs under each joint so nothing gaps when pieces swing
    body=~owned
    for pn,poly,piv in c["parts"]:
        if pn not in("body","bell"):
            d=Image.new("L",(W,H),0); r=40 if name=="stiffles" else 60
            ImageDraw.Draw(d).ellipse([piv[0]-r,piv[1]-r,piv[0]+r,piv[1]+r],fill=255)
            body|=np.array(d)>0
    polys["body"]=body
    parts=[]
    for pn,poly,piv in c["parts"]:
        m=polys[pn]&alpha
        piece=arr.copy(); piece[...,3]=np.where(m,arr[...,3],0)
        ys,xs=np.nonzero(piece[...,3]>20)
        x0,y0,x1,y1=xs.min(),ys.min(),xs.max()+1,ys.max()+1
        crop=Image.fromarray(piece[y0:y1,x0:x1])
        cw,ch=max(1,round((x1-x0)*s)),max(1,round((y1-y0)*s))
        crop=crop.resize((cw,ch),Image.LANCZOS)
        padded=Image.new("RGBA",(cw+2*PAD,ch+2*PAD)); padded.paste(crop,(PAD,PAD))
        card=Image.fromarray(cardboard(np.array(padded),6))
        fn=f"{name}_{pn}"
        card.save(OUT+fn+".webp","WEBP",quality=90,method=6)
        parts.append(dict(name=pn,file=fn,left=round(x0*s)-PAD,top=round(y0*s)-PAD,
                          px=round(piv[0]*s),py=round(piv[1]*s),w=card.width,h=card.height))
    manifest[name]=dict(w=round(W*s),h=round(H*s),parts=parts)
print(json.dumps(manifest, indent=1))
