#include "airplay.hpp"
#include "tracks.hpp"
#include "music.hpp"
#include "alac.hpp"
#include "remote_command.hpp"
#include "hap.hpp"
#include "dacp.hpp"
#include "sdp.hpp"
#include "hls.hpp"
#include <fstream>
#include <iterator>
#include <iostream>
#include <stdexcept>
using namespace castora::airplay;
void check_ads();
void check_fairplay();
static void expect(bool ok, const char *what) {
    if (!ok)
        throw std::runtime_error(what);
}
static void check_pairing(const Identity &id) {
    const std::string peer(32, 'p'), local(32, 'l'), signer(32, 's'), signature(64, 'x');
    Crypto primitives = [&](Primitive op, const std::string &a, const std::string &b) -> std::string {
        switch (op) {
        case Primitive::Agree: return a == peer ? local + std::string(32, 'k') : "";
        case Primitive::Sign: return a == local + peer ? signature : "";
        case Primitive::Verify: return a == signer && b == peer + local + signature ? "\1" : "";
        case Primitive::Sha512: return std::string(64, 'h');
        case Primitive::AesCtr: return b;
        default: return {};
        }
    };
    Pairing connection;
    Request first{"POST", "/pair-verify", "RTSP/1.0", std::string("\1\0\0\0", 4) + peer + signer};
    auto challenge = connection.handle(first, id, primitives);
    expect(challenge.code == 200 && challenge.body == local + signature && connection.pending(), "signed challenge");
    Request finish{"POST", "/pair-verify", "RTSP/1.0", std::string(4, '\0') + signature};
    expect(Pairing{}.handle(finish, id, primitives).code == 403, "proof belongs to its connection");
    expect(connection.handle(finish, id, primitives).code == 200 && connection.verified(), "confirmed proof");
    expect(connection.handle(finish, id, primitives).code == 403, "consumed proof");
}
static void check_record_framing() {
    // The fake authenticates the exact key, nonce and two-byte length used by each call.
    // Actual ChaCha20 and SRP interoperation are exercised by secure_sender on Android.
    std::map<std::string, std::string> sealed;
    Crypto crypto = [&](Primitive operation, const std::string &context, const std::string &payload) -> std::string {
        if (operation == Primitive::Seal) {
            expect(context.size() == 46 && !sealed.count(context), "distinct nonce for each output record");
            sealed[context] = payload;
            return payload + std::string(16, 't');
        }
        auto it = sealed.find(context);
        return operation == Primitive::Open && it != sealed.end() && it->second + std::string(16, 't') == payload
                   ? it->second : std::string{};
    };
    RecordCipher sender, receiver;
    sender.keys = {std::string(32, 'a'), std::string(32, 'b')};
    receiver.keys = {sender.keys.write, sender.keys.read};
    const std::string original(2100, 'p');
    auto wire = original;
    expect(sender.protect(wire, crypto) && wire.size() == original.size() + 3 * 18, "split at 1024 bytes");
    std::string result;
    for (size_t at = 0; at < wire.size(); at += 31)
        expect(receiver.receive(wire.data() + at, std::min<size_t>(31, wire.size()-at), result, crypto), "fragmented records");
    expect(result == original, "whole encrypted response restored");
    expect(!receiver.receive(wire.data(), 1042, result, crypto), "a consumed record cannot be replayed");
    RecordCipher damaged;
    damaged.keys = receiver.keys;
    wire[100] ^= 1;
    result.clear();
    expect(!damaged.receive(wire.data(), 1042, result, crypto) && result.empty(), "corrupt tag delivers no plaintext");
    RecordCipher invalidLength;
    invalidLength.keys = receiver.keys;
    expect(!invalidLength.receive("\x01\x04", 2, result, crypto), "reject oversized record before allocation");
    TransientPair pairing;
    RecordCipher control;
    Request req{"POST", "/pair-setup", "HTTP/1.1", std::string("\6\1\3", 3)};
    req.headers["x-apple-hkp"] = "4";
    expect(pairing.setup(req, crypto, control).code == 403 && !control.keys.active(), "proof requires a challenge");
    req.body = std::string("\6\1\1\6\1\1", 6);
    expect(pairing.setup(req, crypto, control).code == 400 && !control.keys.active(), "reject duplicate TLV state");
}
static void check_sender_resources(const Identity &id) {
    using V = plist::Value;
    using namespace castora::media;
    Control control(id);
    Playback clock;
    Backend backend{[&](const Command &c) {
        if(c.action==Action::Play)clock.state=State::Playing;
        if(c.action==Action::Stop)clock.state=State::Empty;
        return 0;
    },[&]{return clock;}};
    const std::string uri="mlhls://localhost/owned/master.m3u8";
    Request play{"POST","/play","HTTP/1.1",plist::encode(V::dict({{"Content-Location",V::text(uri)},{"uuid",V::text("current")}}))};
    play.headers["x-apple-session-id"]="session";
    expect(control.serve(play,"sender",backend).code==200,"virtual media admitted");
    ResourceBackend reads;
    reads.take=[&]{return std::optional<ResourceRead>{{0,uri,"bytes=16-31"}};};
    expect(control.resourceEvent("other|session",reads).empty(),"only owner receives virtual URL");
    auto issued=control.resourceEvent("sender|session",reads);
    expect(issued.find("<key>FCUP_Response_RequestID</key><integer>0</integer>")!=issued.npos &&
           issued.find("<key>Range</key><string>bytes=16-31</string>")!=issued.npos,"XML resource request and range");
    Request action=play; action.path="/action";
    auto response=V::dict({{"FCUP_Response_URL",V::text(uri)},{"FCUP_Response_RequestID",V::num(0)},
                           {"FCUP_Response_StatusCode",V::num(206)},{"FCUP_Response_Data",V::data("part")},
                           {"FCUP_Response_Headers",V::dict({{"Content-Range",V::text("bytes 16-19/32")}})}});
    action.body=plist::encode(V::dict({{"type",V::text("unhandledURLResponse")},{"params",response}}));
    bool delivered=false;
    reads.deliver=[&](uint64_t n,const std::string &url,int code,const std::string &range,const std::string &data){
        delivered=n==0 && url==uri && code==206 && data=="part" && range=="bytes 16-19/32";return 200;
    };
    expect(control.serve(action,"other",backend,reads).code==409 && !delivered,"other sender cannot answer");
    expect(control.serve(action,"sender",backend,reads).code==200 && delivered,"matched body and range");
    for(const auto &item:{"previous","current"}) {
        action.body=plist::encode(V::dict({{"type",V::text("playlistRemove")},{"params",V::dict({{"item",V::dict({{"uuid",V::text(item)}})}})}}));
        expect(control.serve(action,"sender",backend,reads).code==200,"remove item");
        expect((clock.state==State::Empty)==(std::string(item)=="current"),"ignore stale removal");
    }
}
static void check_remote_seek() {
    using namespace castora::net;
    NetworkRuntime runtime;
    uint16_t port=0;
    Fd listener=endpoint("127.0.0.1",SOCK_STREAM,port), peer(socket(AF_INET,SOCK_STREAM,0));
    auto addr=address("127.0.0.1",port);
    expect(connect(peer.s,reinterpret_cast<sockaddr*>(&addr),sizeof(addr))==0,"event client");
    Fd event(accept(listener.s,nullptr,nullptr));expect(nonblock(event.s),"nonblocking event connection");
    std::optional<MusicCommand> request=MusicCommand{10,7,12500};
    std::vector<std::pair<uint64_t,bool>> replies;
    LiveBackend live;live.command=[&](bool seek){expect(seek,"event only handles seek");auto r=request;request.reset();return r;};
    live.ack=[&](uint64_t id,bool ok){replies.emplace_back(id,ok);};
    RemoteCommand send;
    auto poll=[&]{send.poll(event,live,7,90000);};
    poll();char buf[1024];Request wire;size_t used=0;
    std::string data;
    while(!read_request(data,wire,used)){
        int n=recv(peer.s,buf,sizeof(buf),0);expect(n>0,"outbound command");data.append(buf,n);
    }
    auto body=plist::decode(wire.body);
    expect(wire.path=="/command" && wire.header("cseq")=="1" && body.string("modernMediaRemoteCommand")=="24" &&
           body.get("params")->get("kMRMediaRemoteOptionPlaybackPosition")->real==12.5,"AirPlay 2 seek in seconds");
    auto write=[&](const std::string &s){
        expect(::send(peer.s,s.data(),static_cast<int>(s.size()),0)==static_cast<int>(s.size()),"sender receipt");
        fd_set r;FD_ZERO(&r);FD_SET(event.s,&r);timeval timeout{2,0};
        expect(select(static_cast<int>(event.s+1),&r,nullptr,nullptr,&timeout)>0,"receipt available");poll();
    };
    write("RTSP/1.0 200 OK\r\nCSeq: 1\r\n");expect(replies.empty(),"incomplete receipt");
    write("Content-Length: 0\r\n\r\n");expect(replies.size()==1 && replies.front()==std::make_pair(uint64_t(10),true),"correlated acknowledgement");
    request=MusicCommand{11,6,20000};poll();
    expect(replies.back()==std::make_pair(uint64_t(11),false),"old track rejected before sending");
    request=MusicCommand{12,7,25000};poll();
    write("RTSP/1.0 200 OK\r\nCSeq: 99\r\n\r\n");
    expect(replies.back()==std::make_pair(uint64_t(12),false) && event.s==invalid,"mismatched response fails command");
}
static void check_condensed_hls() {
    const std::string header = "#EXTM3U\r\n#EXT-X-MEDIA-SEQUENCE:14\r\n";
    const std::string tag = "#YT-EXT-CONDENSED-URL:PARAMS=\"seq,token\",PREFIX=\"chunk/\",BASE-URI=\"https://example.test/asset%2Fid/?auth=x%2By\"\r\n";
    const std::string ordinary = "#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\r\n#EXTINF:2.0,\r\n";
    std::string output;
    expect(expand_hls_playlist(header + ordinary + "file.ts\n", output) && output.empty(), "ordinary HLS stays byte-identical");
    expect(expand_hls_playlist(header + tag + ordinary + "chunk/14/a%2Fb\r\n#EXT-X-ENDLIST", output) &&
           output == header + ordinary + "https://example.test/asset%2Fid/seq/14/token/a%2Fb?auth=x%2By\r\n#EXT-X-ENDLIST",
           "encoded signature, parameter order, key tag and line endings preserved");
    for (const std::string &tail : {"chunk/14", "chunk/14/a/b", "other/14/a", "chunk/../a", "chunk//a"})
        expect(!expand_hls_playlist(header + tag + tail, output), "invalid segment does not silently request the wrong URL");
    expect(!expand_hls_playlist(header + tag + tag, output), "reject conflicting URL dictionaries");
    expect(!expand_hls_playlist(header + "#YT-EXT-CONDENSED-URL:BASE-URI=\"file:///tmp\",PREFIX=\"\",PARAMS=\"n\"\n1", output),
           "do not expand file scheme");
    expect(expand_hls_playlist(header + tag + "#EXT-X-STREAM-INF:BANDWIDTH=2000\r\nvariant.m3u8", output) &&
           output.find("variant.m3u8") != output.npos, "variant URI stays relative to its master");
    const auto longBase = std::string(3500, 'x');
    std::string oversized = header + "#YT-EXT-CONDENSED-URL:BASE-URI=\"https://example.test/" + longBase +
                            "\",PARAMS=\"n\",PREFIX=\"seg/\"\n";
    for (int i = 0; i < 1300; ++i) oversized.append("seg/1\n");
    expect(!expand_hls_playlist(oversized, output), "bounded expanded manifest");
}
int main() {
    check_ads();
    check_fairplay();
    check_condensed_hls();
    check_remote_seek();
    for(unsigned channels:{1u,2u}){
        // Owned PyAV-encoded signals. Independently compare every reconstructed PCM sample.
        std::ifstream input(std::string(CASTORA_TEST_FILES)+(channels==2?"/alac-stereo.bin":"/alac-silence.bin"),std::ios::binary);
        const std::string frame{std::istreambuf_iterator<char>(input),std::istreambuf_iterator<char>()};
        std::string pcm;
        expect(alac_pcm16(frame.data(),frame.size(),352,channels,pcm) && pcm.size()==352*channels*2,"complete ALAC frame");
        for(unsigned i=0;i<352;i++)for(unsigned c=0;c<channels;c++){
            size_t j=(i*channels+c)*2;
            auto actual=static_cast<uint16_t>(static_cast<uint8_t>(pcm[j])|(uint16_t(static_cast<uint8_t>(pcm[j+1]))<<8));
            int expected=channels==1?0:static_cast<int>((i*(17+c*6)+3*i*i)%6500)-3250;
            expect(actual==static_cast<uint16_t>(expected),"lossless ALAC predictor and stereo reconstruction");
        }
        expect(!alac_pcm16(frame.data(),frame.size()/2,352,channels,pcm),"truncated ALAC rejected");
    }
    {
        Music music;
        LiveBackend live;
        int64_t position=-1,duration=-1;
        live.progress=[&](int64_t p,int64_t d,bool s,uint64_t){position=p;duration=d;expect(!s,"seek needs a reverse channel");};
        Request r{"SET_PARAMETER","/session","RTSP/1.0","progress: 4294923196/0/44100\r\n",{{"content-type","text/parameters"}}};
        expect(music.parameters(r,44100).code==200,"wrapping RTP progress");
        music.publish(live,false);
        expect(position==1000 && duration==2000,"progress uses negotiated sample units");
        music.fallback(1500, 90000);
        music.publish(live,false);
        expect(position==1000 && duration==2000,"RAOP track clock takes precedence over a DACP poll");
        r.body="progress: 100/125/120\r\n";expect(music.parameters(r,44100).code==400,"inverted clock rejected");
        r.body="progress: 100/24100/0\r\n";expect(music.parameters(r,48000).code==200,"unknown duration");
        music.publish(live,false);expect(position==500 && duration==-1,"unknown duration stays unknown");
        r.headers["content-type"]="application/x-dmap-tagged";
        r.body=std::string("mlit\0\0\0\x0b" "minm\0\0\0\x03" "One",19);
        expect(music.parameters(r,44100).code==200,"bounded nested music metadata");
        std::string title;live.metadata=[&](const auto &t,const auto &,const auto &){title=t;};
        music.publish(live,false);expect(title=="One","sender title");
        r.body.pop_back();expect(music.parameters(r,44100).code==400,"broken tag preserves previous title");
    }
    {
        using namespace castora::net;
        using V=plist::Value;
        NetworkRuntime network;
        Tracks tracks;
        uint16_t senderControlPort=0;
        Fd senderControl=endpoint("127.0.0.1",SOCK_DGRAM,senderControlPort);
        bool active=false;
        int delivered=0;
        LiveBackend live;
        live.open=[&](bool mirror){expect(!mirror,"audio-only admission");active=true;return 200;};
        live.active=[&]{return active;};live.stop=[&]{active=false;};
        live.sample=[&](SampleFormat fmt,const char *p,size_t n,int64_t pts,int rate,int channels){
            expect(fmt==SampleFormat::Pcm16 && n==4 && std::string(p,n)=="badc" && pts==0 &&
                   rate==44100 && channels==2,"decoded RTP header and network PCM order");++delivered;return true;
        };
        V stream;
        expect(audio_sdp("m=audio 0 RTP/AVP 96\r\na=rtpmap:96 L16/44100/2\r\n",stream)==200,"SDP PCM normalized");
        V rejected;
        expect(audio_sdp("m=audio 0 RTP/AVP 96\r\na=rtpmap:96 L16/44100/2\r\na=fpaeskey:protected\r\n",rejected)==501,"protected SDP requires media authentication");
        stream.fields["controlPort"]=V::num(senderControlPort);
        const auto reply=tracks.configure(V::list({stream}),"127.0.0.1",live);
        expect(reply.code==200 && !active,"setup reserves transport only");
        auto description=plist::decode(reply.body);
        auto port=description.get("streams")->array.front().get("dataPort")->integer;
        Fd sock(socket(AF_INET,SOCK_DGRAM,0));
        auto dst=address("127.0.0.1",static_cast<int>(port));
        const std::string packet=std::string("\x80\x60\x01\x00",4)+std::string(8,'\0')+"abcd";
        for(int i=0;i<2;++i) {
            expect(sendto(sock.s,packet.data(),static_cast<int>(packet.size()),0,
                   reinterpret_cast<const sockaddr*>(&dst),sizeof(dst))==static_cast<int>(packet.size()),"RTP send");
            expect(tracks.poll(dst,live),"RTP receive");
        }
        expect(active && delivered==1,"deduplicated media admission");
        auto later=packet;later[3]=2;
        expect(sendto(sock.s,later.data(),static_cast<int>(later.size()),0,reinterpret_cast<const sockaddr*>(&dst),sizeof(dst))>0,"future audio");
        expect(tracks.poll(dst,live) && delivered==1,"briefly hold out-of-order samples");
        char nack[8]{};sockaddr_in ctl{};Length ctlSize=sizeof(ctl);
        expect(recvfrom(senderControl.s,nack,8,0,reinterpret_cast<sockaddr*>(&ctl),&ctlSize)==8 &&
               static_cast<uint8_t>(nack[1])==0xd5 && nack[4]==1 && nack[5]==1 && nack[7]==1,"request missing RTP packet");
        auto wrapped=std::string("\x80\xd6\x00\x01",4)+packet;wrapped[7]=1;
        expect(sendto(senderControl.s,wrapped.data(),static_cast<int>(wrapped.size()),0,reinterpret_cast<const sockaddr*>(&ctl),sizeof(ctl))>0,"retransmission");
        expect(tracks.poll(dst,live) && delivered==3,"recovered missing sample and buffered successor");
        tracks.remove(96,live);expect(!active && !tracks.any(),"last track releases media");
    }
    {
        auto tag = [](const std::string &name,const std::string &bytes) {
            return name + std::string(3, '\0') + static_cast<char>(bytes.size()) + bytes;
        };
        const auto fields=tag("mstt",std::string("\0\0\0\xc8",4))+tag("caps",std::string(1,3));
        auto status=dacp_status(tag("cmst",fields+tag("cast",std::string("\0\0\2\0",4))+tag("cant",std::string("\0\0\0\20",4))));
        expect(status && status->state==3 && status->duration==512 && status->position==496,"DACP uses remaining track time");
        expect(!dacp_status(tag("cmst",fields+tag("caps",std::string(1,4)))),"reject ambiguous source state");
        expect(!dacp_status(tag("cmst",fields).substr(0,13)),"reject truncated status");
        auto registration=dacp_query("ABCD");
        registration[2]=0x84; registration[5]=0; registration[7]=1;
        registration.insert(registration.end(),{0,0,0,30, 0,12, 0,0,0,0,0x13,0x89,4,'p','e','e','r',0});
        auto service=dacp_srv(registration,"abcd");
        expect(service && service->first==5001 && service->second==30,"resolve same DACP ID and TTL");
        expect(!dacp_srv(registration,"ABC0"),"different sender service is ignored");
        registration.pop_back();
        expect(!dacp_srv(registration,"ABCD"),"incomplete SRV cannot supply a target");
    }
    const std::string uuid = "72bc81ae-07ae-4300-a1ce-779954c18bf6";
    const std::string key = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a";
    auto id = identity("Living.Room", uuid, "127.0.0.1", 7368, key);
    check_pairing(id);
    check_record_framing();
    check_sender_resources(id);
    expect(id.name == "Living.Room" && id.device_id == "72:BC:81:AE:07:AE", "DNS label and local identity");
    auto ours = announcement(id);
    const std::string living_room = u8"\u5ba2\u5385\u7535\u89c6";
    auto long_name = identity(std::string(46, 'a') + living_room + u8"\U0001f600" + living_room,
                              uuid, "127.0.0.1", 7368, key);
    auto renamed = long_name.numbered(12);
    expect(renamed.raop_name == "72BC81AE07AE@" + std::string(45, 'a') + " (12)" &&
           renamed.name == std::string(46, 'a') + living_room + " (12)" &&
           renamed.host == long_name.host + "-12" && renamed.pairing_id == id.pairing_id,
           "UTF-8 name budgets and stable receiver identity during a collision");
    expect(answer(ours, id, false).route == DnsRoute::Ignore, "self announcement");
    auto other = id;
    other.host = "different-host";
    other.port = 7369;
    expect(answer(announcement(other), id, false).route == DnsRoute::Conflict, "conflicting unique SRV");
    expect(answer(announcement(other, true), id, false).route == DnsRoute::Ignore, "goodbye ignored for conflict");
    expect(answer(probe(other), id, false).route == DnsRoute::Conflict, "conflict in proposed records");
    for (size_t size = 0; size < ours.size(); ++size) {
        auto partial = Bytes(ours.begin(), ours.begin() + size);
        expect(answer(partial, id, false).route == DnsRoute::Ignore, "truncated DNS answer");
    }
    Bytes query{0x12, 0x34, 0, 0,   0,   1,   0,   0, 0,   0,   0,   0,   8,   '_', 'a', 'i', 'r', 'p', 'l',
                'a',  'y',  4, '_', 't', 'c', 'p', 5, 'l', 'o', 'c', 'a', 'l', 0,   0,   12,  0,   1};
    expect(answer(query, id, false).route == DnsRoute::Multicast, "QM query");
    auto qu = query;
    qu[qu.size() - 2] = 0x80;
    expect(answer(qu, id, false).route == DnsRoute::Unicast, "QU query");
    auto mixed = qu;
    mixed[5] = 2;
    mixed.insert(mixed.end(), {5, '_', 'r', 'a', 'o', 'p', 0xc0, 21, 0, 12, 0, 1});
    const auto dual = answer(mixed, id, false);
    expect(dual.route == DnsRoute::Multicast && dual.packet.at(7) == 2 && dual.packet.at(11) == 5,
           "combined QU AirPlay and QM RAOP browse resolves both services and one shared address");
    query[7] = 1;
    // A sender with a fresh cached PTR need not receive another browse response.
    query.insert(query.end(), {0xc0, 12, 0, 12, 0, 1, 0, 0, 0x11, 0x94, 0, uint8_t(id.name.size() + 3),
                               uint8_t(id.name.size())});
    query.insert(query.end(), id.name.begin(), id.name.end());
    query.insert(query.end(), {0xc0, 12});
    expect(answer(query, id, false).route == DnsRoute::Ignore, "known answers suppressed");
    Request req;
    size_t used;
    expect(read_request("POST /play HTTP/1.1\r\nContent-Length: 3\r\n\r\nab", req, used) == 0, "partial body");
    expect(read_request("POST /play HTTP/1.1\r\nContent-Length: 0\r\nContent-Length: 1\r\n\r\n", req, used) ==
               400,
           "duplicate length");
    expect(read_request("GET / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n", req, used) == 400,
           "ambiguous framing");
    std::string msg = "OPTIONS * RTSP/1.0\r\nCSeq: 2\r\n\r\n";
    expect(read_request(msg + msg, req, used) == 200 && used == msg.size() && req.version == "RTSP/1.0",
           "pipelined request boundary");
    req.body = "Content-Location: http://example.org/a\r\nStart-Position: NaN\r\n";
    expect(!selection(req), "fraction must be finite");
    req.body = "Content-Location: http://example.org/a\r\nStart-Position: 1.1\r\n";
    expect(!selection(req), "fraction bounds");
    req.body = "Content-Location: http://example.org/a\r\nContent-Location: http://example.org/b\r\n";
    expect(!selection(req), "duplicate source");
    std::cout << "DNS-SD identity, conflicts, known answers, bounds, framing and selection passed\n";
}
