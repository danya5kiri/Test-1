"""Generate bounded wheel animations from the exact bundled home artwork.
Usage: python generate_wheels.py path/to/civic_fk7_home_glow.webp output_dir
The static artwork is untouched. Only projected moving wheel pixels are drawn.
"""
from pathlib import Path
import sys
import numpy as np
from scipy.ndimage import map_coordinates, gaussian_filter, gaussian_filter1d, maximum_filter
from PIL import Image

N=320
PHASES=48
# centre, wheel-plane radii, tilt, perspective, crop (left, top, width, height)
GEOMETRIES=[('front',(644.5,276.8,46.5,83,3,-.12),(589,190,115,177)),('rear',(946,248.1,34,71,3.5,-.10),(905,171,86,154))]

def smooth(lo,hi,x):
    z=np.clip((x-lo)/(hi-lo),0,1); return z*z*(3-2*z)

def sample(img,x,y):
    return np.stack([map_coordinates(img[:,:,i],[y,x],order=1,mode='nearest') for i in range(img.shape[2])],axis=-1)

def render(name,geom,box,photo,dst):
    cx,cy,rx,ry,tilt,k=geom
    co,si=np.cos(np.deg2rad(tilt)),np.sin(np.deg2rad(tilt))
    q=(np.arange(N)+.5)*2/N-1
    u,v=np.meshgrid(q,q)
    rr=np.hypot(u,v); theta=np.arctan2(v,u)
    plane=sample(photo,cx+(rx*co*u-ry*si*v)/(1+k*u),cy+(rx*si*u+ry*co*v)/(1+k*u))
    # Angularly normalise the elliptical rim face, not the tyre silhouette.
    a=np.deg2rad(np.arange(0,361,30))
    # Calibrated against the original outer metal rim; angular variation is modest.
    radii=np.array([.865,.855,.825,.815,.82,.83,.855,.86,.86,.855,.86,.865,.865]) if name=='front' else np.array([.865,.85,.835,.83,.84,.85,.86,.86,.865,.866,.865,.866,.865])
    def lip(t):return np.interp(t%(2*np.pi),a,radii)
    def psample(t,r):return sample(plane,(np.cos(t)*r+1)*N/2-.5,(np.sin(t)*r+1)*N/2-.5)
    # Canonical face: completely cover the original spoke endings up to the lip.
    face=psample(theta,rr*lip(theta)/.86)
    rgb=face[:,:,:3]; lum=np.dot(rgb,[.30,.59,.11]); red=np.maximum(0,rgb[:,:,0]-np.maximum(rgb[:,:,1],rgb[:,:,2]))
    # Brake caliper belongs to the vehicle. Remove it from the rotating image.
    # Use neighbouring clean metal from the opposing wheel sector, then build a
    # stationary caliper layer from the red source pixels behind the spokes.
    opp=np.flip(rgb,axis=(0,1)); oppgray=np.dot(opp,[.30,.59,.11])
    redmask=smooth(15,45,red)*smooth(.18,.38,-u)* (1-smooth(.71,.81,rr))
    # Dark graphite, with authentic photo-sampled spoke highlights.
    corrected=lum*(1-redmask)+oppgray*redmask
    corrected=np.clip(corrected,5,220)
    # When rotating, the centre badge is rendered from the rotating source too.
    # Subtle neutral metal tint, rather than spinning the red reflections around the tyre.
    base=np.stack([corrected*.95,corrected*.99,corrected*1.04],axis=-1)
    base=base*(1-(1-smooth(.115,.19,rr))[...,None])+rgb*(1-smooth(.115,.19,rr))[...,None]
    # Source red caliper, filled only on its original side and placed behind bright spokes.
    bmask=redmask*(1-smooth(.60,.78,rr)); bc=gaussian_filter(maximum_filter(bmask,size=9),1.4)
    bcolor=np.zeros_like(base); bcolor[:,:,0]=100+44*bc; bcolor[:,:,1]=12+10*bc; bcolor[:,:,2]=16+12*bc
    # Rim ring is not rotated: preserve lighting, but remove stationary spoke ends
    # by using a smoothed angular estimate of the metal edge.
    ang=np.linspace(-np.pi,np.pi,720,endpoint=False)
    rad=np.linspace(0,1.04,256)
    aa,rad_grid=np.meshgrid(ang,rad)
    lipstrip=psample(aa,rad_grid*lip(aa)/.86)[:,:,:3]
    rings=gaussian_filter1d(lipstrip, sigma=18,axis=1,mode='wrap')
    rings=gaussian_filter1d(rings, sigma=.8,axis=0,mode='nearest')
    left,top,w,h=box
    xx,yy=np.meshgrid(np.arange(left,left+w),np.arange(top,top+h));dx=xx-cx;dy=yy-cy
    X=(co*dx+si*dy)/rx;Y=(-si*dx+co*dy)/ry
    div=1-k*X;U=X/div;V=Y/div
    R=np.hypot(U,V);T=np.arctan2(V,U);C=R*.86/lip(T)
    ring=sample(rings,(T+np.pi)/(2*np.pi)*720,C/1.04*255)
    # Coverage reaches beyond the metal edge, with feather solely in the rubber.
    coverage=(1-smooth(.895,.98,C))*255
    coverage*=1-smooth(.975,1.03,R)
    source=photo[ top:top+h,left:left+w,:3]
    ringmix=smooth(.775,.845,C)[...,None]
    rubbermix=smooth(.87,.96,C)[...,None]
    # For visual motion at high speed, use a short angular shutter exposure instead
    # of repeating a low-frequency spoke pattern that flickers/strobes.
    def rotate(angle,arc):
        n=1 if arc==0 else 19 if arc<1 else 181
        col=0
        for off in np.linspace(-arc/2,arc/2,n):
            at=T+angle+off
            d=sample(base,(np.cos(at)*C+1)*N/2-.5,(np.sin(at)*C+1)*N/2-.5)
            col=col+d/n
        # Keep brake visible between dark metal, never painted across spokes.
        B=sample(bc[:,:,None],(np.cos(T)*C+1)*N/2-.5,(np.sin(T)*C+1)*N/2-.5)[:,:,0]
        BC=sample(bcolor,(np.cos(T)*C+1)*N/2-.5,(np.sin(T)*C+1)*N/2-.5)
        af=B*(1-smooth(24,87,np.mean(col,axis=-1)))
        col=col*(1-af[...,None])+BC*af[...,None]
        # Fixed lip blends into the real sidewall with no duplicated rim or spoke tips.
        col=col*(1-ringmix)+ring*ringmix
        # A tiny rotating tone variation in the rubber: the silhouette and static lighting stay fixed.
        tyre_t=psample(T+angle,R)[:,:,:3]; orig_t=psample(T,R)[:,:,:3]
        variation=np.clip(np.mean(tyre_t-orig_t,axis=-1),-13,13)*.23
        tire=np.clip(source+variation[...,None],0,255)
        col=col*(1-rubbermix)+tire*rubbermix
        return np.dstack([np.clip(col,0,255),coverage]).astype('uint8')
    # 48 sharp + 48 modest-shutter frames, plus one averaged disc for fast driving.
    # 8 columns; all coordinates are fixed source pixels, no runtime perspective warps.
    count=2*PHASES+1
    sheet=Image.new('RGBA',(8*w,((count+7)//8)*h))
    for i in range(count):
        phase=(i%PHASES)*2*np.pi/PHASES
        if i==2*PHASES:phase=0
        arc=0 if i<PHASES else .60 if i<2*PHASES else 2*np.pi
        frame=Image.fromarray(rotate(phase,arc),'RGBA')
        sheet.paste(frame,((i%8)*w,(i//8)*h))
    sheet.save(dst/f'wheel223_{name}.webp',lossless=True,method=4)
    return sheet

def main():
    src=Path(sys.argv[1]);dst=Path(sys.argv[2]);dst.mkdir(parents=True,exist_ok=True)
    im=Image.open(src).convert('RGBA');assert im.size==(1199,447)
    photo=np.array(im,dtype=np.float32)
    for name,g,b in GEOMETRIES:render(name,g,b,photo,dst)
if __name__=='__main__':main()
