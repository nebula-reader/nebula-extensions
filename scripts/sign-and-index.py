#!/usr/bin/env python3
"""Sign CI APKs with Nebula extension keystore, generate index.json/repo.json/index.min.json.
Usage: sign-and-index.py <ci-apk-dir> <out-dir>
Reads source metadata from repo-src/src/**/build.gradle.kts declarations baked below via APK badging + module map.
"""
import subprocess, json, pathlib, hashlib, shutil, sys, re
ROOT=pathlib.Path.home()/"workspace/nebula-extensions"
SIGN=ROOT/"signing"; PW=(SIGN/"keystore-password.txt").read_text().strip()
APKSIGNER=str(pathlib.Path.home()/"workspace/nebula-sdk/build-tools/37.0.0/apksigner")
AAPT=str(pathlib.Path.home()/"workspace/nebula-sdk/build-tools/37.0.0/aapt2")
BASE="https://raw.githubusercontent.com/aianimation6753-sketch/nebula-extensions/repo"
FINGER="c5ac2c2e33b4b86ad099aebc43ad5b2a51c79a7f0443f91b8605bf9da111dfb0"
# module -> (name, contentWarning, [(sourceName, lang, homeUrl, versionId, explicitId)])
MODULES={
 "kiryuu":("Kiryuu","MIXED",[("Kiryuu","id","https://v8.kiryuu.to",1,3639673976007021338)]),
 "natsu":("Natsu","SAFE",[("Natsu","id","https://natsu.one",1,None)]),
 "shinigami":("Shinigami","SAFE",[("Shinigami","id","https://s1.shinigami.mx",1,3411809758861089969)]),
 "komikucom":("Komiku.com","SAFE",[("Komiku.com","id","https://01.komiku.asia",1,None)]),
 "komikindo":("Komikindo","NSFW",[("Komikindo","id","https://komikindo.blog",1,None)]),
 "bacakomik":("BacaKomik","SAFE",[("BacaKomik","id","https://bacakomik.cx",1,None)]),
 "manhwaindo":("Manhwa Indo","MIXED",[("Manhwa Indo","id","https://www.manhwaindo.my",1,None)]),
 "luvyaa":("Luvyaa","MIXED",[("Luvyaa","id","https://v6.luvyaa.co",1,None)]),
 "rosyscans":("Rosyscans","MIXED",[("Rosyscans","id","https://rosyscans.com",1,None)]),
 "roseveil":("Roseveil","MIXED",[("Roseveil","id","https://roseveil.my.id",2,None)]),
 "ainzscansid":("Ainz Scans","SAFE",[("Ainz Scans","id","https://v1.ainzscans.uk",1,6828652413569586396)]),
}
def source_id(name,lang,vid,explicit):
    if explicit: return explicit
    h=hashlib.md5(f"{name.lower()}/{lang}/{vid}".encode()).digest()
    return int.from_bytes(h[:8],"big",signed=True)
def badging(apk):
    out=subprocess.check_output([AAPT,"dump","badging",str(apk)],text=True)
    pkg=re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'",out)
    label=re.search(r"application-label:'([^']+)'",out)
    return pkg.group(1),int(pkg.group(2)),pkg.group(3),(label.group(1) if label else pkg.group(1))
def main():
    src,out=pathlib.Path(sys.argv[1]),pathlib.Path(sys.argv[2])
    (out/"apk").mkdir(parents=True,exist_ok=True); (out/"icon").mkdir(exist_ok=True)
    exts=[]; legacy=[]
    for apk in sorted(src.glob("*.apk")):
        pkg,vc,vn,label=badging(apk)
        suffix=pkg.rsplit(".",1)[-1].lower()
        if suffix=="mangadex":
            langs=["all","af","sq","ar","az","eu","be","bn","bg","my","ca","zh-Hans","zh-Hant","cv","hr","cs","da","nl","en","eo","et","fil","fi","fr","ka","de","el","he","hi","hu","ga","id","it","ja","jv","kk","ko","la","lt","ms","mn","ne","no","fa","pl","pt-BR","pt","ro","ru","sr","sk","es-419","es","sv","ta","te","th","tr","uk","ur","uz","vi"]
            name,cw,sources="MangaDex","MIXED",[("MangaDex",l,"https://mangadex.org",1,None) for l in langs]
        else:
            name,cw,sources=MODULES[suffix]
        signed=out/"apk"/apk.name
        subprocess.check_call([APKSIGNER,"sign","--ks",str(SIGN/"nebula-extensions.jks"),"--ks-key-alias","nebula-ext","--ks-pass",f"pass:{PW}","--key-pass",f"pass:{PW}","--out",str(signed),str(apk)])
        cert=subprocess.check_output([APKSIGNER,"verify","--print-certs",str(signed)],text=True)
        assert FINGER in cert.replace(":","").lower(), f"signer mismatch {apk}"
        icon_src=next((ROOT/"repo-src/src").rglob(f"{suffix}/res/mipmap-xxxhdpi/ic_launcher.png.b64"),None) or next((ROOT/"repo-src/src").rglob("Luvyaa/res/mipmap-xxxhdpi/ic_launcher.png.b64"),None) if suffix=="luvyaa" else icon_src
        if icon_src:
            import base64; (out/"icon"/f"{pkg}.png").write_bytes(base64.b64decode(icon_src.read_text()))
        srcs=[{"id":source_id(n,l,v,e),"name":n,"language":l,"homeUrl":u,"mirrorUrls":[],"message":None} for n,l,u,v,e in sources]
        exts.append({"name":name,"packageName":pkg,"resources":{"apkUrl":f"{BASE}/apk/{apk.name}","iconUrl":f"{BASE}/icon/{pkg}.png"},"extensionLib":".".join(vn.split(".")[:2]),"versionCode":vc,"versionName":vn,"contentWarning":f"CONTENT_WARNING_{cw}","sources":srcs})
        legacy.append({"name":f"Tachiyomi: {name}","pkg":pkg,"apk":apk.name,"lang":"all" if suffix=="mangadex" else "id","code":vc,"version":vn,"nsfw":1 if cw=="NSFW" else 0,"sources":[{"id":s["id"],"lang":s["language"],"name":s["name"],"baseUrl":s["homeUrl"]} for s in srcs]})
    index={"name":"Nebula Extensions","badgeLabel":"Nebula","signingKey":FINGER,"contact":{"website":"https://nebula-reader.pages.dev","discord":None},"extensionList":{"extensions":exts},"extensionListUrl":None}
    (out/"index.json").write_text(json.dumps(index,indent=2))
    (out/"repo.json").write_text(json.dumps({"index_v2":f"{BASE}/index.json","meta":{"name":"Nebula Extensions","shortName":"Nebula","website":"https://nebula-reader.pages.dev","signingKeyFingerprint":FINGER}},indent=2))
    (out/"index.min.json").write_text(json.dumps(legacy,indent=2))
    print(f"signed+indexed {len(exts)} extensions -> {out}")
if __name__=="__main__": main()
