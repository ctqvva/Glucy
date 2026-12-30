#!/usr/bin/env python3
"""Exercise the production watch Clone lane preparation and native commit proof."""
from pathlib import Path
import os
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CPP = ROOT / "Common/src/main/cpp"
source = (CPP / "sensoren.hpp").read_text()
start = source.index("  int prepareWearCloneLane(")
method = source[start:source.index("\n  // An authenticated watch source", start)]
roster_start = source.index("  bool sendWearCloneRoster(")
roster = source[roster_start:source.index("\n  int update(", roster_start)]
fixture = r'''
#include <cassert>
#include <functional>
#include <string>
#include <string_view>
#include "wearclonesource.hpp"

using crypt_t = int;
struct Host {
    bool wearos = false, hasname = true, receive = false, pass = true;
    std::string name = "WCS-0123456789a";
    bool receivedatafrom() const { return receive; }
    bool haspass() const { return pass; }
    const char *getname() const { return name.c_str(); }
};
struct ScanData { uint32_t t; int value = 100; bool valid() const { return value > 0; } };
using senddata_t = unsigned char;
struct sensor { int identity; uint16_t next = 9, prev = 8; };
struct subdata { const senddata_t *data; int offset, length; };

struct SensorGlucoseData {
    ScanData scan{42};
    WearCloneCommitProof committed;
    bool shareable = true;
    bool canShareWearCloneReadOnly() const { return shareable; }
    const ScanData *lastValidStream() const { return &scan; }
    int wearCloneCommitSource(uint32_t t) const { return committed.source(t); }
};
static std::string profile = "old";
static long long accepted = 42;
static int expectedSource = 1;
static bool sourceApplied = false;
bool javaMaySendWearCloneLane(const char *, long long time, int source) { return time == accepted && source == expectedSource && !sourceApplied; }
std::string javaExportCalibrationProfile(const char *) { return profile; }
std::string javaWearCloneLaneProfile(const char *id, long long time, int source, bool capable) {
    return time == accepted && source == expectedSource && (!sourceApplied || capable) && !profile.empty()
        ? (sourceApplied ? "owned:"+profile : profile) : "";
}
struct Connect {
    int writes = 0, capability = 2, probes = 0;
    bool declineFirst = false;
    int offerWearCloneProfile(crypt_t *, const char *serial, const std::string &json) {
        ++writes;
        if (after) after();
        return !ok ? 0 : (declineFirst && std::string_view(serial) == "sensor" ? 2 : 1);
    }
    int probeWearClonePresentation(crypt_t *) { ++probes; return capability; }
    std::vector<int> rosterOffsets;
    std::vector<int> rosterIds;
    int32_t rosterLast = -1;
    bool senddata(crypt_t *, const std::vector<subdata> &parts, std::string_view path) {
        assert(path == "sensors/sensors.dat");
        rosterOffsets.clear(); rosterIds.clear();
        for (auto &part : parts) {
            rosterOffsets.push_back(part.offset);
            if (part.offset == 0) rosterLast = *reinterpret_cast<const int32_t *>(part.data);
            else {
                const auto &record = *reinterpret_cast<const sensor *>(part.data);
                assert(record.next == 0 && record.prev == 0);
                rosterIds.push_back(record.identity);
            }
        }
        return true;
    }
    bool ok = true;
    std::function<void()> after;
    bool pushMirrorCalibrationProfile(crypt_t *, const std::string &path,
                                      const std::string &json) {
        assert(path == "mirror/calibration/sensor.json");
        assert(json == (sourceApplied ? "owned:"+profile : profile));
        ++writes;
        if (after) after();
        return ok;
    }
};
struct Sender {
    sensor descriptors[4] = {{11}, {22}, {33}, {44}};
    static constexpr std::string_view sensorfile = "sensors/sensors.dat";
    sensor *getsensor(int i) { return &descriptors[i]; }
    const char *shortsensorname_chars(int i) { return i == 0 ? "sensor" : "another"; }
'''
main = r'''
};
int main() {
    Host host;
    assert(isWearCloneSourceHost(host));
    host.wearos = true; assert(!isWearCloneSourceHost(host)); host.wearos = false;
    host.receive = true; assert(!isWearCloneSourceHost(host)); host.receive = false;
    host.pass = false; assert(!isWearCloneSourceHost(host)); host.pass = true;
    host.name = "WCS-0123456789!"; assert(!isWearCloneSourceHost(host));
    SensorGlucoseData lane, second;
    Connect connection;
    Sender sender;
    auto prepare = [&](SensorGlucoseData &sensor) {
        return sender.prepareWearCloneLane(nullptr, &connection, 0, &sensor);
    };
    // Marking ownership before the native write is insufficient.
    assert(prepare(lane) == 2 && connection.writes == 0);
    lane.committed.note(42, true);
    assert(prepare(lane) == 1 && connection.writes == 1);
    // Secondary or unrelated peer lane does not inherit the first lane proof.
    assert(prepare(second) == 2 && connection.writes == 1);
    // A peer row at the exact same time cannot replace the local commit proof.
    lane.committed.note(42, false);
    assert(prepare(lane) == 2 && connection.writes == 1);
    lane.committed.note(42, true);
    connection.after = [] { accepted = -1; };
    assert(prepare(lane) == 2 && connection.writes == 2);
    accepted = 42;
    connection.after = [] { profile = "new"; };
    assert(prepare(lane) == 2 && connection.writes == 3);
    connection.after = {};
    std::string exactProfile;
    assert(sender.prepareWearCloneLane(nullptr, &connection, 0, &lane, &exactProfile) == 1 &&
           connection.writes == 4);
    assert(exactProfile == "new");
    profile = "changed";
    assert(!sender.wearCloneLaneStillAllowed(0, &lane, exactProfile));
    profile = "new";
    connection.ok = false;
    assert(prepare(lane) == 0 && connection.writes == 5);
    connection.ok = true; profile = "";
    assert(prepare(lane) == 2 && connection.writes == 5);
    // Relay is not a local commit. It must match the independent companion
    // receipt; losing that exact receipt blocks the already-stored lane.
    profile = "new"; lane.committed.noteCompanion(42);
    assert(!lane.committed.matches(42) && lane.committed.source(42) == 2);
    assert(prepare(lane) == 2 && connection.writes == 5);
    expectedSource = 2;
    assert(prepare(lane) == 1 && connection.writes == 6);
    lane.committed.note(42, true);
    assert(prepare(lane) == 2 && connection.writes == 6);
    expectedSource = 1;
    // A native Dexcom identity contains its pairing material. Even a fresh
    // locally committed lane cannot emit a profile or reach the roster.
    second.shareable = false;
    second.committed.note(42, true);
    assert(prepare(second) == 2 && connection.writes == 6);
    assert(!sender.wearCloneLaneStillAllowed(0, &second, profile));
    const int ordinaryProbes = connection.probes;
    // Source-integrated output is ambiguous to an old receiver, so skip only
    // this lane. A broken transport is not an unsupported capability.
    sourceApplied = true;
    assert(prepare(lane) == 2 && connection.writes == 6 && connection.probes == ordinaryProbes + 1);
    connection.capability = 0;
    assert(prepare(lane) == 0 && connection.writes == 6);
    connection.capability = 1;
    assert(sender.prepareWearCloneLane(nullptr, &connection, 0, &lane, &exactProfile) == 1);
    assert(exactProfile == "owned:new" && connection.writes == 7);
    lane.committed.noteCompanion(42); expectedSource = 2;
    assert(prepare(lane) == 1 && connection.writes == 8);
    connection.after = [] { sourceApplied = false; };
    assert(prepare(lane) == 2 && connection.writes == 9);
    connection.after = {};
    assert(!sender.wearCloneLaneStillAllowed(0, &lane, exactProfile));
    // Removing integration keeps standard profile content.
    const int probes = connection.probes;
    assert(prepare(lane) == 1 && connection.probes == probes + 1 && connection.writes == 10);
    // One rejected profile (including an ordinary unintegrated one) defers
    // just that lane; the same sender connection accepts the subsequent sensor.
    second.shareable = true; second.committed.noteCompanion(42);
    connection.declineFirst = true;
    for (bool integrated : {false,true}) {
        sourceApplied = integrated;
        assert(prepare(lane) == 2);
        assert(sender.prepareWearCloneLane(nullptr, &connection, 1, &second) == 1);
    }
    sourceApplied = false; connection.declineFirst = false;
    int rosterCursor = 0;
    assert(sender.sendWearCloneRoster(nullptr, &connection, {0, 3}, rosterCursor));
    assert((connection.rosterIds == std::vector<int>{11, 44}));
    assert((connection.rosterOffsets == std::vector<int>{0, sizeof(sensor), 4*sizeof(sensor)}));
    assert(rosterCursor == 4 && connection.rosterLast == 3);
    // A formerly skipped lower slot is not lost behind the overall cursor.
    assert(sender.sendWearCloneRoster(nullptr, &connection, {1}, rosterCursor));
    assert((connection.rosterIds == std::vector<int>{22}));
    assert(rosterCursor == 4 && connection.rosterLast == 3);
    // Exact native row copy does not accidentally include a subsequent peer append.
    ScanData source[] = {{40, 100}, {42, 110}, {43, 333}};
    int raw[] = {99, 109, 333};
    uint16_t temps[] = {310, 311, 399};
    WearClonePollSnapshot<ScanData, int> snap;
    lane.committed.note(42, true);
    assert(snap.capture(source, raw, temps, 0, 2, [&](uint32_t t) { return lane.committed.matches(t); }));
    source[1].value = 177; raw[1] = 176; temps[1] = 390;
    assert(snap.terminal == 42 && snap.polls.size() == 2 && snap.polls[1].value == 110);
    assert(snap.raw[1] == 109 && snap.temperatures[1] == 311);
    WearClonePollSnapshot<ScanData, int> rejected;
    assert(!rejected.capture(source, raw, temps, 0, 3, [&](uint32_t t) { return lane.committed.matches(t); }));
}
'''
with tempfile.TemporaryDirectory() as temp:
    src = Path(temp) / "source.cpp"
    out = Path(temp) / "source"
    src.write_text(fixture + method + roster + main)
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++20", "-DWEAROS",
                    "-I", str(CPP), str(src), "-o", str(out)], check=True)
    subprocess.run([str(out)], check=True)
print("Wear Clone host role, exact commit, handback, calibration, sparse roster and immutable capture checks passed")

# The capability uses the existing zero-length file-query frame; no payload is
# sent or accepted until the authenticated receiver gives the exact answer.
commands = (CPP / "net/sendcommands.cpp").read_text()
probe = commands[commands.index("int Connect::probeWearClonePresentation("):
                 commands.index("// Negotiated WCS receivers")]
wire = r'''
#include <cassert>
#include <cstdint>
#include <cstring>
#include <memory>
#include <string_view>
#include "net/MirrorCalibrationExchange.hpp"
using crypt_t = int;
static constexpr int saskfile = 31;
struct askfile { uint16_t com, namelen; uint32_t off, len; char name[]; };
struct dataonly { int32_t len; };
struct Connect {
    bool writeOk = true, readOk = true;
    int32_t peerLength = -1;
    int reads = 0;
    bool s_noacksendcommand(crypt_t *, const uint8_t *data, size_t n) {
        const auto *q = reinterpret_cast<const askfile *>(data);
        assert(n % 4 == 0 && n >= sizeof(askfile) + q->namelen);
        assert(q->com == saskfile && q->off == 0 && q->len == 0);
        const auto path = std::string_view(q->name, q->namelen - 1);
        assert(path == "mirror/wear-source/calibration-presentation-v1" &&
               q->name[q->namelen-1] == 0);
        return writeOk;
    }
    std::unique_ptr<dataonly> receivedataonly_s(crypt_t *, int n) {
        assert(n == 0); ++reads;
        return readOk ? std::make_unique<dataonly>(dataonly{peerLength}) : nullptr;
    }
    int probeWearClonePresentation(crypt_t *);
};
'''
with tempfile.TemporaryDirectory() as temp:
    src = Path(temp) / "wire.cpp"
    out = Path(temp) / "wire"
    src.write_text(wire + probe + r'''
int main() {
    Connect c;
    for (int32_t legacy : {-1, 0, 2, INT32_MAX}) {
        c.peerLength = legacy;
        assert(c.probeWearClonePresentation(nullptr) == 2);
    }
    c.peerLength = 1; assert(c.probeWearClonePresentation(nullptr) == 1);
    c.readOk = false; assert(c.probeWearClonePresentation(nullptr) == 0);
    c.writeOk = false; assert(c.probeWearClonePresentation(nullptr) == 0 && c.reads == 6);
}
''')
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++20", "-I", str(CPP),
                    str(src), "-o", str(out)], check=True)
    subprocess.run([str(out)], check=True)
print("Wear Clone representation probe: positive support, old receivers and broken transports")

# Exercise actual receiver methods with the actual sender's wire slices. The
# roster stands in for its mmap; the per-directory terminal simulates polls.dat
# already written before stream completion/roster. No physical sensors involved.
receiver = (CPP / "net/getcommand.cpp").read_text()
curve = (CPP / "curve/appcurve.cpp").read_text()
net_types = (CPP / "net/comtypes.hpp").read_text()
sensor_record = source[source.index("struct sensor {"):source.index("extern void sendstartsensors")]
receive_record = source[source.index("  int mergeWearCloneRosterRecord("):source.index("  // Existing Clone framing")]
path_lookup = receiver[receiver.index("static std::string extractMirrorSensorSerial("):receiver.index("static std::string mirrorSensorSerialForPath(")]
receive_roster = receiver[receiver.index("static bool mergeWearCloneRoster("):receiver.index("static bool savefileonce(", receiver.index("static bool mergeWearCloneRoster("))]
refresh_path = receiver[receiver.index("static bool refreshMirrorReceivedStream("):receiver.index("static void mirrorSyncRecentSensorForPath(")]
completion = curve[curve.index("void processglucosevalue(int sendindex, int newstart) {"):]
completion = completion[:completion.index("\n}") + 2]
wire_types = net_types[net_types.index("struct datel {"):net_types.index("struct renderstruct {")]
receiver_fixture = r'''
#include <algorithm>
#include <cassert>
#include <cstdint>
#include <cstring>
#include <ctime>
#include <map>
#include <string>
#include <string_view>
#include <vector>
using crypt_t = int;
using senddata_t = uint8_t;
using sensorname_t = char[17];
constexpr int sensornamelen = 16, stdMaxDaysSI = 15, maxSIhours = 360;
constexpr uint16_t LISTEND = 0xFFFF;
constexpr uint8_t sensorFinished = 1, sensorRemovedByUser = 2;
#define LOGGER(...) do {} while(0)
#define logprint(...) do {} while(0)
'''+sensor_record+wire_types+r'''
static_assert(sizeof(sensor) == 32);
struct subdata {const senddata_t *data; int offset, datalen;};
struct ScanData {time_t t;};
struct SensorGlucoseData {
    ScanData sample;
    int back = -1;
    void backstream(int start) {back = start;}
    const ScanData *lastValidStream() const {return &sample;}
    bool refreshMirrorPollStorage() const {return true;}
};
struct Connect {
    bool corrupt = false;
    bool senddata(crypt_t *, const std::vector<subdata> &, std::string_view);
};
struct Sensoren {
    struct Info {int32_t last, current;};
    Info header;
    std::vector<sensor> records;
    std::map<std::string, SensorGlucoseData> histories;
    int links = 0;
    Sensoren(std::vector<sensor> r) : header{int32_t(r.size())-1, r.empty() ? -1 : 0}, records(std::move(r)) {}
    Info *infoblockptr() {return &header;}
    int last() const {return header.last;}
    void sensorlistmap() {records.resize(last()+1);}
    sensor *sensorlist() {return records.data();}
    sensor *getsensor(int i) {return &records.at(i);}
    int getmaxhistory() {return 1024;}
    void setmaxhistory(int) {assert(false);}
    void setindices() {++links;}
    int sensorindex(std::string_view name) {
        for (int i=0; i<=last(); ++i) if (records[i].fullname()==name) return i;
        return -1;
    }
    void terminal(std::string name, time_t time) {histories.insert_or_assign(name, SensorGlucoseData{{time}});}
    SensorGlucoseData *getSensorData(int i) {
        assert(i>=0 && i<=last());
        auto it=histories.find(std::string(records[i].fullname()));
        return it==histories.end() ? nullptr : &it->second;
    }
    static constexpr std::string_view sensorfile = "sensors/sensors.dat";
'''+receive_record+roster+r'''
};
struct Backup {void resensordata(int) {}} backupObject;
Backup *backup=&backupObject;
Sensoren *sensors=nullptr;
constexpr int maxbluetoothage=300;
std::vector<std::string> synced;
void javaMirrorSyncSensor(const char *id, bool full, int transport, const char *identity) {
    assert(full && transport==1 && std::string_view(identity)=="wear-source:WCS-0123456789a");
    synced.emplace_back(id);
}
'''+completion+path_lookup+refresh_path+receive_roster+r'''
bool Connect::senddata(crypt_t *, const std::vector<subdata> &parts, std::string_view path) {
    assert(path=="sensors/sensors.dat");
    std::vector<uint8_t> header(sizeof(fileonce_t)+parts.size()*sizeof(datel));
    auto *frame=reinterpret_cast<fileonce_t *>(header.data());
    frame->nr=parts.size();
    std::vector<uint8_t> payload;
    for (size_t i=0; i<parts.size(); ++i) {
        frame->gegs[i]={parts[i].offset,parts[i].datalen};
        payload.insert(payload.end(), parts[i].data, parts[i].data+parts[i].datalen);
    }
    if (corrupt) ++frame->gegs[1].off;
    return mergeWearCloneRoster(frame,payload.data(),1,"wear-source:WCS-0123456789a");
}
sensor record(const char *name,int finished=0) {
    sensor result{};
    std::strncpy(result.name,name,sizeof(result.name)-1);
    result.finished=finished;
    result.present=1;
    result.starttime=1700000000;
    return result;
}
int main() {
    Connect conn;
    Sensoren watch({record("WATCH-LANE",sensorFinished),record("NOT-SHARED"),record("SECOND-WATCH")});
    Sensoren phone({record("LOCAL-LANE",sensorFinished),record("WATCH-LANE",sensorFinished),record("OTHER-LANE")});
    sensors=&phone;
    phone.terminal("WATCH-LANE",time(nullptr));
    phone.terminal("LOCAL-LANE",time(nullptr));
    int cursor=0;
    // Legacy ordinary Clone continues routing by sender index.
    assert(mirrorLocalSensorIndex("sensors/WATCH-LANE/info.dat",0,false)==0);
    // WCS stream completion selects the exact receiver identity at a different index.
    const int local=mirrorLocalSensorIndex("sensors/WATCH-LANE/info.dat",0,true);
    assert(local==1);
    processglucosevalue(local,3);
    assert(phone.records[0].finished==sensorFinished && phone.records[1].finished==0);
    assert(phone.histories.at("WATCH-LANE").back==3 && phone.histories.at("LOCAL-LANE").back==-1);
    // Production sparse roster must not re-finish the target, overwrite another slot,
    // shrink the high-water mark, or copy the sender's local current identity.
    assert(watch.sendWearCloneRoster(nullptr,&conn,{0},cursor));
    assert(phone.last()==2 && phone.header.current==0 && phone.records[0].fullname()=="LOCAL-LANE");
    assert(phone.records[1].finished==0 && phone.records[2].fullname()=="OTHER-LANE");
    assert((synced==std::vector<std::string>{"WATCH-LANE"}));
    // Preserve a local user removal even while the sender publishes fresh data.
    phone.records[1].markRemovedByUser();
    processglucosevalue(local,3);
    assert(watch.sendWearCloneRoster(nullptr,&conn,{0},cursor));
    assert(phone.records[1].wasRemovedByUser());
    // First stream can arrive before the sparse roster, and must not act on the
    // unrelated sensor at the wire slot or fall back to the last local slot.
    assert(mirrorLocalSensorIndex("sensors/SECOND-WATCH/info.dat",2,true)==-1);
    phone.terminal("SECOND-WATCH",time(nullptr));
    assert(watch.sendWearCloneRoster(nullptr,&conn,{2},cursor));
    assert(phone.last()==3 && phone.records[3].fullname()=="SECOND-WATCH" && phone.records[3].finished==0);
    assert(mirrorLocalSensorIndex("sensors/SECOND-WATCH/info.dat",2,true)==3);
    assert(phone.records[2].fullname()=="OTHER-LANE" && phone.header.current==0);
    assert(watch.sendWearCloneRoster(nullptr,&conn,{2},cursor));
    assert(phone.last()==3); // no duplicate slot from a retry
    // Roster alone or a stale terminal does not authorize an active sensor.
    Sensoren empty({}); sensors=&empty; cursor=0;
    empty.terminal("WATCH-LANE",time(nullptr)-10000);
    assert(watch.sendWearCloneRoster(nullptr,&conn,{0,2},cursor));
    assert(empty.last()==1 && empty.records[0].finished==sensorFinished && empty.records[1].finished==sensorFinished);
    assert(empty.header.current==-1);
    // A malformed frame is rejected before changing the roster.
    Sensoren intact({record("LOCAL-LANE")}); sensors=&intact; cursor=0; conn.corrupt=true;
    assert(!watch.sendWearCloneRoster(nullptr,&conn,{0,2},cursor));
    assert(intact.last()==0 && intact.records[0].fullname()=="LOCAL-LANE");
}
'''
with tempfile.TemporaryDirectory() as temp:
    src = Path(temp) / "receiver.cpp"
    out = Path(temp) / "receiver"
    src.write_text(receiver_fixture)
    subprocess.run([os.environ.get("CXX", "c++"), "-std=c++20", str(src), "-o", str(out)], check=True)
    subprocess.run([str(out)], check=True)
print("Wear Clone receiver exact identity, tombstones, roster-before/after-stream and sparse coexistence checks passed")
