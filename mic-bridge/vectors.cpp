#include "bridge.hpp"

namespace lx {
void vectors() {
    auto require = [](bool condition, const char* what) {
        if (!condition) throw std::runtime_error(what);
    };
    // Fixed vectors in Android SelfTest.broadcast(), including the truncated tag.
    auto bytes = [](const auto& data) {
        string hex;
        const char* digits = "0123456789ABCDEF";
        for (BYTE x : data) { hex += digits[x >> 4]; hex += digits[x & 15]; }
        return hex;
    };
    auto on = request(On, {0x12,0x34,0x56,0x78,0,0x11,0x22,0x33,0x44,0x55,0x66,0x77});
    auto off = request(Off, {1,2,3,4,0xa1,0xb2,0xc3,0xd4,0xe5,0xf6,7,0x18});
    require(bytes(on) == "4C5830344D494331011234567800112233445566779E3097483160C97D07F771AB7E998207",
            "MIC_ON vector");
    require(bytes(off) == "4C5830344D4943310201020304A1B2C3D4E5F6071872A6893C0FE564C00F0D5AA06851E45A",
            "MIC_OFF vector");
    auto reply = ack(on);
    require(bytes(reply) == "4C5830344D4943318112345678001122334455667700770295F9D17E400A6BB3BF6C2BD70C09",
            "ACK vector");
    require(valid(on, reply.data(), 38), "ACK");
    reply[21] ^= 1;
    require(!valid(on, reply.data(), 38), "bad ACK");
    Buffer b;
    std::array<BYTE, packetBytes> data{0x40};
    b.feed(data.data(), data.size(), 1);
    data.fill(0);
    b.feed(data.data(), data.size(), 2);
    short out[6]{};
    b.render(out, 6);
    require(!out[0] && b.available() == frames * 2, "preroll");
    b.feed(data.data(), data.size(), 3);
    b.render(out, 6);
    constexpr short expected[] = {7,8,9,9,9,9};
    require(!memcmp(out, expected, sizeof(out)), "ADPCM");
    Switch s{1000, 3000};
    require(s.sample(true, 0) == Task::wait && s.sample(true, 1000) == Task::activate, "debounce ON");
    s.started(1000);
    require(s.sample(false, 2000) == Task::wait && s.sample(false, 3000) == Task::release, "debounce OFF");
}
} // namespace lx
