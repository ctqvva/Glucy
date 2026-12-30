#!/usr/bin/env python3
"""Exercise the production Watch Clone capability and pre-ACK profile dispatch."""
from pathlib import Path
import os
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CPP = ROOT / "Common/src/main/cpp"
source = (CPP / "net/getcommand.cpp").read_text()
wire = (CPP / "net/comtypes.hpp").read_text()

def take(text, start, end):
    start = text.index(start)
    return text[start:text.index(end, start)]

validated = take(source, "struct ValidatedFileOnce {", "static bool isCloneRecoveryNamespace(")
validate = take(source, "static bool validateFileOnce(", "static bool validateCloneRecoveryRead(")
fileonce_dispatch = take(source, "        case sfileonce:", "        default:;")
helpers = take(source, "static bool sendWearClonePresentationCapability(", "static bool sendMirrorCalibrationProfile(")
auth = take(source, "    const bool wearCloneReceiver =", "\nLOGGERTAG(\"interpret len")
ask = take(source, "        case saskfile:", "        case sasklastnum:")
# Compile the production early return paths before the generic writable file
# opening; the rest of the real fileonce handler remains the legacy path.
fileonce = source[source.index("static bool savefileonce(", source.index("static bool mergeWearCloneRoster(")):]
fileonce = fileonce[:fileonce.index("    int fp=filedata.open(name);")]
wire_types = take(wire, "struct datel {", "struct renderstruct {") + take(wire, "struct askfile {", "struct asklastnum {")
fixture = r'''
#include <cassert>
#include <cstdint>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <string>
#include <string_view>
#include <utility>
#include <vector>
#include "net/MirrorCalibrationExchange.hpp"
#include "wearclonesource.hpp"
using senddata_t=uint8_t; using crypt_t=int;
constexpr uint16_t saskfile=15, sfileonce=17;
#define LOGARTAG(...) do {} while(0)
template<int alignment> int aligner(int n){return (n+alignment-1)&~(alignment-1);}
template<int alignment, class T> struct ardeleter {
    void operator()(T *p) const { ::operator delete[](p,std::align_val_t(alignment)); }
};
'''+wire_types+r'''
struct Host {
    bool wearos=false, hasname=true, password=true, receive=true;
    std::string name="WCS-0123456789a";
    bool haspass() const {return password;}
    bool receivedatafrom() const {return receive;}
    const char *getname() const {return name.c_str();}
    const char *getICEname() const {return "legacy";}
    bool ICE=false;
};
Host hostObject;
struct Connect {
    std::vector<uint8_t> reply;
    int ordinaryReads=0, ordinaryProfiles=0;
    bool replyOk=true;
    int cloneTransportCode() const { return 1; }
    bool r_noacksendcommand(crypt_t *, const senddata_t *data, size_t size) {
        if (!replyOk) return false;
        reply.assign(data,data+size); return true;
    }
    bool sendfile(crypt_t *, const char *, uint32_t, uint32_t) {++ordinaryReads; return true;}
    std::pair<int,int> ask(Host *host,crypt_t *ctx,senddata_t *data,int len);
};
bool bridgeReady=true, applyAccepted=false;
int applyCalls=0, ordinaryWrites=0, rosterWrites=0;
std::string applied, nativeId, sourceIdentity;
'''+validated+validate+r'''
bool javaWearCloneSourceProfileBridgeReady(){return bridgeReady;}
bool javaApplyWearCloneSourceProfile(const char *json,const char *id,const char *identity){
    ++applyCalls;
    if (!applyAccepted) return false;
    applied=json; nativeId=id; sourceIdentity=identity; return true;
}
enum class CloneRecoveryPathKind {none};
CloneRecoveryPathKind classifyCloneRecoveryPath(std::string_view){return CloneRecoveryPathKind::none;}
bool isAuthenticatedCloneRecovery(Host *,crypt_t *,CloneRecoveryPathKind){return true;}
bool javaCloneRecoveryBridgeReady(){return true;}
bool validateCloneRecoveryRead(CloneRecoveryPathKind,uint32_t,uint32_t){return true;}
bool validateCloneRecoveryWrite(CloneRecoveryPathKind,const fileonce_t *,const ValidatedFileOnce &){return true;}
bool saveCloneRecoveryVirtualFile(CloneRecoveryPathKind,const fileonce_t *,const ValidatedFileOnce &,int){assert(false);return false;}
static bool savefileonce(const fileonce_t *,int,const char *,bool);
bool sendCloneRecoveryVirtualFile(Connect *,crypt_t *,CloneRecoveryPathKind,std::string_view,uint32_t,uint32_t){assert(false);return false;}
bool sendMirrorCalibrationProfile(Connect *c,crypt_t *,std::string_view,uint32_t,uint32_t){++c->ordinaryProfiles;return true;}
bool mergeWearCloneRoster(const fileonce_t *,const uint8_t *,int,const char *){++rosterWrites;return true;}
'''+helpers+r'''
std::pair<int,int> Connect::ask(Host *host,crypt_t *ctx,senddata_t *data,int len){
    int it=0,comlen=0; bool ret=false;
'''+auth+r'''
    switch (reinterpret_cast<const askfile *>(data)->com) {
'''+ask+fileonce_dispatch+r'''
    default:assert(false);}
    return {ret?it:-1,comlen};
}
'''+fileonce+r'''
    ++ordinaryWrites; return true;
}
std::vector<uint8_t> probe(std::string path,uint32_t offset,uint32_t length) {
    std::vector<uint8_t> frame(sizeof(askfile)+path.size()+1,0);
    auto *ask=reinterpret_cast<askfile *>(frame.data());
    ask->com=saskfile;ask->namelen=path.size()+1;ask->off=offset;ask->len=length;
    memcpy(ask->name,path.c_str(),path.size()+1);return frame;
}
std::vector<uint8_t> write(std::string path,std::string bytes,int offset=0,int nr=1,int flags=0){
    const int length=aligner<4>(sizeof(fileonce_t)+nr*sizeof(datel)+path.size()+1+bytes.size());
    std::vector<uint8_t> frame(length,0);
    auto *f=reinterpret_cast<fileonce_t *>(frame.data());
    f->com=sfileonce;f->totlen=length;f->nr=nr;f->namelen=path.size()+1;f->dowith=flags;f->gegs[0]={offset,static_cast<int>(bytes.size())};
    auto *p=reinterpret_cast<uint8_t *>(f->gegs+nr);
    memcpy(p,path.c_str(),path.size()+1);memcpy(p+path.size()+1,bytes.data(),bytes.size());return frame;
}
int result(Connect &c,Host &host,crypt_t *ctx,uint32_t offset,uint32_t n) {
    auto frame=probe(std::string(wearClonePresentationCapabilityPath),offset,n);
    c.reply.clear(); auto outcome=c.ask(&host,ctx,frame.data(),frame.size());
    assert(c.ordinaryReads==0 && c.ordinaryProfiles==0);
    const auto wireBytes=aligner<alignof(dataonly)>(sizeof(dataonly)+(n<=mirrorCalibrationMaximumBytes?n:0));
    assert(c.reply.size()==static_cast<size_t>(wireBytes));
    assert(n<=mirrorCalibrationMaximumBytes ? outcome.first==static_cast<int>(frame.size()) : outcome.first==-1);
    return reinterpret_cast<const dataonly *>(c.reply.data())->len;
}
bool writeProfile(std::string path,std::string bytes,bool wear=true,int offset=0,int nr=1,int flags=0){
    auto frame=write(path,bytes,offset,nr,flags);
    return savefileonce(reinterpret_cast<const fileonce_t *>(frame.data()),1,"wear-source:WCS-0123456789a",wear);
}
int offerResult(Connect &c,Host &host,crypt_t *ctx,std::string path,std::string bytes,
                int offset=0,int nr=1,int flags=0,bool excess=false) {
    auto frame=write(path,bytes,offset,nr,flags);
    if (excess) {
        frame.resize(frame.size()+4);
        reinterpret_cast<fileonce_t *>(frame.data())->totlen=frame.size();
    }
    c.reply.clear();
    auto outcome=c.ask(&host,ctx,frame.data(),frame.size());
    if (outcome.first<0) {
        assert(c.reply.empty());
        return 0;
    }
    assert(outcome.first==frame.size() && c.reply.size()==sizeof(dataonly));
    return reinterpret_cast<const dataonly *>(c.reply.data())->len;
}
int main(){
    Connect c;Host host;crypt_t ctx=1;
#if defined(__ANDROID__) && !defined(WEAROS)
    assert(result(c,host,&ctx,0,0)==1);
#else
    assert(result(c,host,&ctx,0,0)==-1);
#endif
    assert(result(c,host,nullptr,0,0)==-1);
    host.name="ordinary";assert(result(c,host,&ctx,0,0)==-1);
    host.name="WCS-0123456789a";host.password=false;assert(result(c,host,&ctx,0,0)==-1);
    host.password=true;host.receive=false;assert(result(c,host,&ctx,0,0)==-1);
    host.receive=true;host.wearos=true;assert(result(c,host,&ctx,0,0)==-1);host.wearos=false;
    bridgeReady=false;assert(result(c,host,&ctx,0,0)==-1);bridgeReady=true;
    assert(result(c,host,&ctx,1,0)==-1 && result(c,host,&ctx,0,4)==-1);
    assert(result(c,host,&ctx,0,mirrorCalibrationMaximumBytes+1)==-1);
    // The exact virtual file never falls through to read or write persistent storage.
    assert(!writeProfile(std::string(wearClonePresentationCapabilityPath),"{}",false));
    assert(!writeProfile(std::string(wearClonePresentationCapabilityPath),"{}",true));
    assert(ordinaryWrites==0);
    auto ordinary=probe("mirror/calibration/SYNTHETIC.json",0,0);
    assert(c.ask(&host,&ctx,ordinary.data(),ordinary.size()).first>0 && c.ordinaryProfiles==1);
    auto normalFile=probe("sensors/sensors.dat",0,0);
    assert(c.ask(&host,&ctx,normalFile.data(),normalFile.size()).first>0 && c.ordinaryReads==1);
#if defined(__ANDROID__) && !defined(WEAROS)
    const std::string path="mirror/calibration/SYNTHETIC.json";
    const std::string plain=R"({"revision":1})";
    const std::string envelope=R"({"representation":"SourceApplied","profile":{"revision":1}})";
    // Hook drives transport acknowledgement; rejected profile never falls back to
    // generic disk save (which previously could acknowledge an unapplied object).
    assert(!writeProfile(path,plain));assert(applyCalls==1 && ordinaryWrites==0);
    applyAccepted=true;
    assert(writeProfile(path,plain));assert(applied==plain && nativeId=="SYNTHETIC" && sourceIdentity=="wear-source:WCS-0123456789a");
    assert(writeProfile(path,envelope));assert(applied==envelope && applyCalls==3 && ordinaryWrites==0);
    assert(!writeProfile(path,""));assert(!writeProfile(path,plain,true,1));assert(!writeProfile(path,plain,true,0,2));
    assert(!writeProfile(path,plain,true,0,1,1));assert(!writeProfile(path,std::string("{\0}",3)));
    assert(!writeProfile(path,std::string(mirrorCalibrationMaximumBytes+1,'x')));
    bridgeReady=false;assert(!writeProfile(path,plain));bridgeReady=true;
    assert(applyCalls==3 && ordinaryWrites==0);
    assert(writeProfile(path,plain,false));assert(ordinaryWrites==1 && applyCalls==3);
#else
    assert(writeProfile("mirror/calibration/SYNTHETIC.json","{}",true));
    assert(ordinaryWrites==1 && applyCalls==0);
#endif
    const std::string offer=std::string(wearClonePresentationOfferPrefix)+"SIBI:SYNTHETIC.json";
    assert(wearClonePresentationOfferSerial(offer)=="SIBI:SYNTHETIC");
    assert(wearClonePresentationOfferSerial(std::string(wearClonePresentationOfferPrefix)+".json").empty());
    assert(wearClonePresentationOfferSerial(std::string(wearClonePresentationOfferPrefix)+"..json").empty());
    assert(wearClonePresentationOfferSerial(std::string(wearClonePresentationOfferPrefix)+"...json").empty());
    assert(wearClonePresentationOfferSerial(std::string(wearClonePresentationOfferPrefix)+"one/two.json").empty());
    assert(wearClonePresentationOfferSerial(std::string(wearClonePresentationOfferPrefix)+"one\\two.json").empty());
    assert(wearClonePresentationOfferSerial(std::string(wearClonePresentationOfferPrefix)+"no-suffix").empty());
    const int ordinaryBefore=ordinaryWrites;
    assert(!writeProfile(offer,"{}",true));
    assert(!writeProfile(offer,"{}",false));
    auto offerRead=probe(offer,0,0);
    assert(c.ask(&host,&ctx,offerRead.data(),offerRead.size()).first==-1 && c.ordinaryReads==1);
    const int callsBefore=applyCalls;
    applyAccepted=false;
    // Do not tear down the link on a valid profile rejection; it has no
    // effect on ordinary lanes next to the rejected lane.
#if defined(__ANDROID__) && !defined(WEAROS)
    assert(offerResult(c,host,&ctx,offer,"{}")==2);
    applyAccepted=true;
    assert(offerResult(c,host,&ctx,offer,R"({"revision":2})")==1);
    assert(nativeId=="SIBI:SYNTHETIC" && sourceIdentity=="wear-source:WCS-0123456789a");
    assert(applyCalls==callsBefore+2);
    const int validCalls=applyCalls;
    // Every malformed frame fails transport before invoking Java or writing
    // files. The namespace also reserves malformed basenames.
    assert(offerResult(c,host,&ctx,offer,"")==0);
    assert(offerResult(c,host,&ctx,offer,"{}",1)==0);
    assert(offerResult(c,host,&ctx,offer,"{}",0,2)==0);
    assert(offerResult(c,host,&ctx,offer,"{}",0,1,1)==0);
    assert(offerResult(c,host,&ctx,offer,"{}",0,1,0,true)==0);
    assert(offerResult(c,host,&ctx,offer,std::string("{\0}",3))==0);
    assert(offerResult(c,host,&ctx,offer,std::string(mirrorCalibrationMaximumBytes+1,'x'))==0);
    assert(offerResult(c,host,&ctx,std::string(wearClonePresentationOfferPrefix)+"bad/path.json","{}")==0);
    assert(offerResult(c,host,nullptr,offer,"{}")==0);
    host.name="ordinary";assert(offerResult(c,host,&ctx,offer,"{}")==0);host.name="WCS-0123456789a";
    host.password=false;assert(offerResult(c,host,&ctx,offer,"{}")==0);host.password=true;
    host.receive=false;assert(offerResult(c,host,&ctx,offer,"{}")==0);host.receive=true;
    host.wearos=true;assert(offerResult(c,host,&ctx,offer,"{}")==0);host.wearos=false;
    bridgeReady=false;assert(offerResult(c,host,&ctx,offer,"{}")==0);bridgeReady=true;
    assert(applyCalls==validCalls);
    c.replyOk=false;
    assert(offerResult(c,host,&ctx,offer,"{}")==0);
    c.replyOk=true;
    assert(applyCalls==validCalls+1); // actual reply write failure still fails transport
#else
    assert(offerResult(c,host,&ctx,offer,"{}")==0);
    assert(applyCalls==callsBefore);
#endif
    assert(ordinaryWrites==ordinaryBefore);
    assert(writeProfile("sensors/sensors.dat","{}",true));assert(rosterWrites==1);
}
'''
with tempfile.TemporaryDirectory() as temp:
    src = Path(temp) / "receiver.cpp"
    out = Path(temp) / "receiver"
    src.write_text(fixture)
    for flavor in (["-D__ANDROID__"], ["-D__ANDROID__", "-DWEAROS"], []):
        subprocess.run([os.environ.get("CXX", "c++"), "-std=c++20", *flavor,
                        "-I", str(CPP), str(src), "-o", str(out)], check=True)
        subprocess.run([str(out)], check=True)
print("Watch Clone native capability, legacy profile ACK and negotiated accepted/declined dispatch checks passed (Mobile, Wear, non-Android)")
