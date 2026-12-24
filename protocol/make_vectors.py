"""Independent reference for the shared test data. Run: python3 make_vectors.py"""
import json, hashlib, hmac, unicodedata
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives import hashes, serialization as s
H=lambda *p: hashlib.sha256(b''.join(p)).digest()
def hk(k,salt,info): return HKDF(hashes.SHA256(),32,salt,info).derive(k)
mac=lambda k,*p: hmac.new(k,b''.join(p),hashlib.sha256).digest()
a=ec.derive_private_key(0x1f2e3d4c5b6a79881122334455667788990011223344556677889900aabbccdd,ec.SECP256R1())
b=ec.derive_private_key(0x0badc0de0badc0de0badc0de0badc0de0badc0de0badc0de0badc0de0badc0de,ec.SECP256R1())
pub=lambda k:k.public_key().public_bytes(s.Encoding.X962,s.PublicFormat.UncompressedPoint)
pP,pM=pub(a),pub(b); nP,nM=bytes(range(16)),bytes(range(100,116))
secret=hk(a.exchange(ec.ECDH(),b.public_key()),nP+nM,b'flash pair v1')
code=(int.from_bytes(H(b'flash code',pP,pM,nP,nM)[:4],'big')&0x7fffffff)%1000000
sP,sM=bytes(range(16,32)),bytes(range(200,216))
keys={i:hk(secret,sP+sM,i.encode()).hex() for i in ['ble p2m','ble m2p','tcp p2m','tcp m2p']}
k=bytes.fromhex(keys['ble p2m'])
seal=[AESGCM(k).encrypt(b'\0'*4+i.to_bytes(8,'big'),t.encode(),None).hex() for i,t in enumerate(['hello','','{"op":"hi"}'])]
BAD='\\:*?"<>|'
def comp(c):
    c=unicodedata.normalize('NFC',c)
    c=''.join('_' if ch in BAD or ord(ch)<32 or 127<=ord(ch)<160 else ch for ch in c).rstrip(' .')
    if c.startswith('.'): c='_'+c
    if len(c.encode())>200:
        dot=c.rfind('.'); ext=c[dot:] if dot>0 and len(c[dot:].encode())<=20 else ''
        stem=c[:len(c)-len(ext)] if ext else c
        while len((stem+ext).encode())>200: stem=stem[:-1]
        c=stem+ext
    return c
def clean(p):
    o=[comp(c) for c in p.split('/') if c not in('','.','..')]
    return '/'.join(c for c in o if c) or 'file'
paths=['photo.jpg','../../etc/passwd','/abs/x.txt','Trip/day 1/a.jpg','a\\b:c.txt','.zshrc','...','','a//b/./c','Cafe\u0301.txt','emoji \U0001F600.png','name. ','x'*250+'.jpeg','bad\x07bell.txt','\u00e9'*150+'.md','CON?.txt']
def uniq(n,have):
    if n not in have: return n
    d=n.rfind('.'); st,ex=(n[:d],n[d:]) if d>0 else (n,'')
    i=2
    while f'{st} ({i}){ex}' in have: i+=1
    return f'{st} ({i}){ex}'
un=[('a.jpg',[]),('a.jpg',['a.jpg']),('a.jpg',['a.jpg','a (2).jpg']),('Trip',['Trip']),('.x',['.x']),('a.tar.gz',['a.tar.gz'])]
json.dump(dict(privP=format(a.private_numbers().private_value,'064x'),privM=format(b.private_numbers().private_value,'064x'),
 pubP=pP.hex(),pubM=pM.hex(),nP=nP.hex(),nM=nM.hex(),commit=H(pP,nP).hex(),code=f'{code:06d}',secret=secret.hex(),id=H(b'flash id',secret)[:8].hex(),
 okPhone=mac(secret,b'phone ok').hex(),okMac=mac(secret,b'mac ok').hex(),sP=sP.hex(),sM=sM.hex(),
 authMac=mac(secret,b'mac',sP,sM).hex(),authPhone=mac(secret,b'phone',sP,sM).hex(),keys=keys,sealed=seal,sealedPlain=['hello','','{"op":"hi"}'],
 paths=[[p,clean(p)] for p in paths],unique=[[n,h,uniq(n,h)] for n,h in un]),open('vectors.json','w'),indent=1)
