package com.neoiptv.player

// All resources are served by the TV itself. No analytics, CDN, cloud, or storage.
// HTTP cannot authenticate the page against an active network attacker.
// The AES-GCM payload protects against passive observation of the local traffic.
internal object PairWeb {
    val page = """
<!doctype html>
<html lang="tr">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="referrer" content="no-referrer">
<title>NEO IPTV | TV’ye hesap ekle</title>
<style>
:root{color-scheme:dark;--bg:#0a101d;--panel:#111c2d;--border:#283a50;--accent:#6be4df;--muted:#a7b6c9;color:#f2f7ff;font-family:system-ui,-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif}
*{box-sizing:border-box}body{margin:0;min-height:100vh;background:radial-gradient(ellipse at 95% 0,#18364b 0,transparent 50%),var(--bg);padding:28px 18px 40px}
main{max-width:480px;margin:auto}.brand{font-weight:850;letter-spacing:1px;font-size:23px;margin-bottom:26px}.brand span{color:var(--accent)}.status{display:inline-flex;align-items:center;gap:8px;color:var(--accent);font-size:13px;font-weight:650}.dot{width:8px;height:8px;background:var(--accent);border-radius:100%}
h1{font-size:30px;line-height:1.13;letter-spacing:-.8px;margin:10px 0}p{font-size:15px;color:var(--muted);line-height:1.5;margin:0 0 20px}.panel{border:1px solid var(--border);border-radius:22px;background:var(--panel);padding:20px;margin:20px 0 0;box-shadow:0 14px 36px #0004}
.tabs{display:grid;grid-template-columns:1fr 1fr;gap:6px;background:#080f1c;padding:5px;border-radius:12px;margin-bottom:22px}.tabs label{position:relative;cursor:pointer;display:block;text-align:center;padding:12px 6px;border-radius:9px;font-size:14px;color:var(--muted);font-weight:700}.tabs input{position:absolute;opacity:0;width:1px;height:1px}.tabs label:has(input:checked){background:#254456;color:var(--accent)}.tabs label:has(input:focus-visible){outline:2px solid var(--accent)}
.field{display:block;font-size:13px;font-weight:650;color:#d9e7f3;margin:14px 0 7px}input.entry{font:inherit;font-size:16px;width:100%;padding:14px;border:1px solid var(--border);color:white;background:#0a1423;border-radius:11px;outline:none}input.entry:focus{border-color:var(--accent);box-shadow:0 0 0 2px #6be4df22}input::placeholder{color:#78899e}button{font:inherit;font-weight:800;border:0;border-radius:12px;background:var(--accent);color:#08202a;padding:16px;width:100%;margin-top:23px;cursor:pointer}button:disabled{opacity:.45;cursor:default}.note{color:var(--muted);font-size:12px;line-height:1.5;margin:18px 0 0}.message{font-size:15px;line-height:1.5;margin-top:16px;color:#ffd59d;overflow-wrap:anywhere}.message.ok{color:var(--accent)}[hidden]{display:none!important}.check{background:#123d3b;color:var(--accent);border-radius:50%;display:grid;place-items:center;width:54px;height:54px;font-size:32px;margin-bottom:18px}
</style>
</head>
<body>
<main>
<div class="brand">NEO <span>IPTV</span></div>
<div class="status"><span class="dot"></span> Yerel TV eşleştirmesi</div>
<h1>TV’ye hesabını ekle</h1>
<p>Yayın bilgilerini gir ve televizyonundaki onay düğmesine bas. Ek uygulama gerekmez.</p>
<section class="panel" id="accountPanel">
<form id="account" autocomplete="off">
<div class="tabs" role="group" aria-label="Hesap türü">
<label><input type="radio" id="xtream" checked>Xtream Codes</label>
<label><input type="radio" id="m3u">M3U / M3U8</label>
</div>
<label class="field" for="accountName">Hesap adı</label>
<input class="entry" id="accountName" type="text" value="IPTV hesabım" maxlength="120" required>
<label class="field" id="addressLabel" for="address">Sunucu adresi</label>
<input class="entry" id="address" type="url" placeholder="https://sunucu:port" maxlength="12000" inputmode="url" autocapitalize="none" spellcheck="false" required>
<div id="xtreamFields">
<label class="field" for="user">Kullanıcı adı</label>
<input class="entry" id="user" type="text" maxlength="1024" autocapitalize="none" spellcheck="false" autocomplete="off" required>
<label class="field" for="password">Şifre</label>
<input class="entry" id="password" type="password" maxlength="1024" autocomplete="off" required>
</div>
<button id="send" type="submit" disabled>TV’ye gönder</button>
<div class="message" id="message" role="status"></div>
</form>
<p class="note">Yalnızca kendi TV’niz ve güvenilir ev ağınızda kullanın. Tarayıcı ekranı yerel HTTP ile açılır; hesabınız şifreli veri olarak iletilir. Ağdaki aktif araya girme saldırılarına karşı uygulama içi QR yöntemini tercih edin.</p>
</section>
<section class="panel" id="success" hidden>
<div class="check">✓</div>
<h2>TV hesabını aldı</h2>
<p>Televizyon ekranından hesabı onayla. Sağlayıcı bilgileri doğrulandıktan sonra hesabın eklenecek.</p>
</section>
<noscript>Bu eşleştirme için JavaScript etkin olmalı.</noscript>
</main>
<script>
"use strict";
// AES-256 and GCM (NIST SP 800-38D), needed because WebCrypto subtle is
// unavailable on an ordinary local HTTP origin. Uses browser CSPRNG for IVs.
// Frame format matches the Kotlin application and authenticates the ACK.
function gf8(a,b) {
  let r=0;
  for(let i=0;i<8;i++){if(b&1)r^=a;a=((a<<1)^((a&128)?283:0))&255;b>>>=1;}
  return r;
}
function invert8(a) {
  if(a===0)return 0;
  let r=1,b=a,e=254;
  while(e){if(e&1)r=gf8(r,b);b=gf8(b,b);e>>>=1;}
  return r;
}
function rot8(a,n){return ((a<<n)|(a>>>(8-n)))&255;}
const S=new Uint8Array(256);
for(let i=0;i<256;i++){const x=invert8(i);S[i]=x^rot8(x,1)^rot8(x,2)^rot8(x,3)^rot8(x,4)^99;}
function expand(key){
  if(key.length!==32)throw Error("key");
  const w=new Uint8Array(240);w.set(key);let n=32,rc=1;
  while(n<240){
    let t=w.slice(n-4,n);
    if(n%32===0){t=Uint8Array.of(S[t[1]]^rc,S[t[2]],S[t[3]],S[t[0]]);rc=gf8(rc,2);}
    else if(n%32===16)t=t.map(x=>S[x]);
    for(let i=0;i<4;i++,n++)w[n]=w[n-32]^t[i];
  }
  return w;
}
function aes(block,w){
  let a=block.slice();
  for(let i=0;i<16;i++)a[i]^=w[i];
  for(let round=1;round<=14;round++){
    const b=a.map(x=>S[x]);
    for(let c=0;c<4;c++)for(let r=0;r<4;r++)a[c*4+r]=b[((c+r)%4)*4+r];
    if(round!==14){
      for(let c=0;c<16;c+=4){
        const x=a.slice(c,c+4);
        a[c]=gf8(x[0],2)^gf8(x[1],3)^x[2]^x[3];
        a[c+1]=x[0]^gf8(x[1],2)^gf8(x[2],3)^x[3];
        a[c+2]=x[0]^x[1]^gf8(x[2],2)^gf8(x[3],3);
        a[c+3]=gf8(x[0],3)^x[1]^x[2]^gf8(x[3],2);
      }
    }
    for(let i=0;i<16;i++)a[i]^=w[16*round+i];
  }
  return a;
}
function asBig(bytes){let n=0n;for(const b of bytes)n=(n<<8n)|BigInt(b);return n;}
function asBytes(n){const b=new Uint8Array(16);for(let i=15;i>=0;i--){b[i]=Number(n&255n);n>>=8n;}return b;}
function mul128(x,y){
  let r=0n,v=y;
  const R=0xe1000000000000000000000000000000n;
  for(let i=127n;i>=0n;i--){if((x>>i)&1n)r^=v;v=(v>>1n)^((v&1n)?R:0n);}
  return r;
}
function ghash(aad,cipher,h){
  let y=0n;
  for(const bytes of [aad,cipher])for(let i=0;i<bytes.length;i+=16){
    const b=new Uint8Array(16);b.set(bytes.subarray(i,i+16));y=mul128(y^asBig(b),h);
  }
  return mul128(y^((BigInt(aad.length)*8n<<64n)|(BigInt(cipher.length)*8n)),h);
}
function gcm(key,iv,aad,data,tag){
  if(iv.length!==12)throw Error("iv");
  const w=expand(key),j=new Uint8Array(16);j.set(iv);j[15]=1;
  const ctr=j.slice(),v=new DataView(ctr.buffer),out=new Uint8Array(data.length);
  for(let i=0;i<data.length;i+=16){
    v.setUint32(12,(v.getUint32(12)+1)>>>0);
    const stream=aes(ctr,w);
    for(let k=0;k<16&&i+k<data.length;k++)out[i+k]=data[i+k]^stream[k];
  }
  const h=asBig(aes(new Uint8Array(16),w));
  const calc=asBytes(asBig(aes(j,w))^ghash(aad,tag?data:out,h));
  if(tag){
    if(tag.length!==16||!equal(calc,tag))throw Error("authentication");
    return out;
  }
  return join(out,calc);
}
function join(...arrays){const out=new Uint8Array(arrays.reduce((n,a)=>n+a.length,0));let i=0;for(const a of arrays){out.set(a,i);i+=a.length;}return out;}
function equal(a,b){if(a.length!==b.length)return false;let d=0;for(let i=0;i<a.length;i++)d|=a[i]^b[i];return d===0;}
function decode(s){if(!s||!(/^[A-Za-z0-9_-]+$/).test(s))throw Error("code");return Uint8Array.from(atob(s.replace(/-/g,"+").replace(/_/g,"/")+"=".repeat((4-s.length%4)%4)),c=>c.charCodeAt(0));}
const MAGIC=0x4e505131;
function packet(key,token,payload,iv){
  const bytes=new TextEncoder().encode(JSON.stringify(payload));
  if(bytes.length>65520)throw Error("size");
  const encrypted=gcm(key,iv,join(token,Uint8Array.of(1)),bytes);
  const head=new Uint8Array(36),view=new DataView(head.buffer);
  view.setUint32(0,MAGIC);head.set(token,4);head.set(iv,20);view.setUint32(32,encrypted.length);
  return join(head,encrypted);
}
function readAck(key,token,bytes){
  if(bytes.length<52||bytes.length>65572)throw Error("ack");
  const v=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength);
  if(v.getUint32(0)!==MAGIC||!equal(token,bytes.subarray(4,20))||v.getUint32(32)!==bytes.length-36)throw Error("ack");
  const plain=gcm(key,bytes.subarray(20,32),join(token,Uint8Array.of(2)),bytes.subarray(36,bytes.length-16),bytes.subarray(bytes.length-16));
  if(JSON.parse(new TextDecoder().decode(plain)).received!==true)throw Error("ack");
}
// UI and local HTTP transfer
const el=id=>document.getElementById(id);
const form=el("account"),send=el("send"),message=el("message");
let token=null,key=null,xtream=true;
function changeType(isXtream){
  xtream=isXtream;el("xtream").checked=isXtream;el("m3u").checked=!isXtream;
  el("xtreamFields").hidden=!isXtream;el("user").required=isXtream;el("password").required=isXtream;
  el("user").disabled=!isXtream;el("password").disabled=!isXtream;
  el("addressLabel").textContent=isXtream?"Sunucu adresi":"M3U / M3U8 adresi";
  el("address").placeholder=isXtream?"https://sunucu:port":"https://sunucu/liste.m3u8";
}
el("xtream").addEventListener("change",()=>changeType(true));
el("m3u").addEventListener("change",()=>changeType(false));
changeType(true);
try{
  const p=new URLSearchParams(location.hash.slice(1));
  if(p.get("v")!=="1")throw Error("code");
  token=decode(p.get("t"));key=decode(p.get("k"));
  if(token.length!==16||key.length!==32||!crypto.getRandomValues)throw Error("code");
  // Remove secret from address bar/history after loading it into memory.
  history.replaceState(null,"",location.pathname);
  send.disabled=false;
}catch(e){token=null;key=null;message.textContent="QR kodu eksik veya geçersiz. TV’den yeni kod okut.";}
form.addEventListener("submit",async event=>{
  event.preventDefault();
  if(!key||send.disabled)return;
  const name=el("accountName").value.trim(),address=el("address").value.trim();
  const user=xtream?el("user").value.trim():"",password=xtream?el("password").value:"";
  let parsed;
  try{parsed=new URL(address);}catch(e){message.textContent="Geçerli bir HTTP veya HTTPS adresi gir.";return;}
  if(!["http:","https:"].includes(parsed.protocol)||!name||(xtream&&(!user||!password))){message.textContent="Gerekli bilgileri kontrol et.";return;}
  send.disabled=true;message.textContent="TV’ye gönderiliyor…";
  const abort=new AbortController(),timer=setTimeout(()=>abort.abort(),15000);
  try{
    const body=packet(key,token,{name,xtream,address,user,password},crypto.getRandomValues(new Uint8Array(12)));
    const res=await fetch("/pair",{method:"POST",headers:{"Content-Type":"application/octet-stream"},body,cache:"no-store",credentials:"omit",redirect:"error",signal:abort.signal});
    if(!res.ok)throw Error("network");
    readAck(key,token,new Uint8Array(await res.arrayBuffer()));
    el("password").value="";el("user").value="";el("address").value="";
    key.fill(0);token.fill(0);key=null;token=null;
    el("accountPanel").hidden=true;el("success").hidden=false;
  }catch(e){message.textContent="Gönderilemedi. Aynı ağda olduğunuzu kontrol et. Kodun süresi bittiyse TV’den yeni QR okut.";send.disabled=false;}
  finally{clearTimeout(timer);}
});
</script>
</body>
</html>
""".trimIndent()
}
