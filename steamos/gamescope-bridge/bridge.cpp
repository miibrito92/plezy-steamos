// gamescope-bridge: runs a Wayland app inside gamescope (Steam Game Mode) with what gamescope's own Wayland server lacks.
//
//   gamescope-bridge [--layers] [--fullscreen] [--tv-scale] [--steam-window] -- command [args...]
//
// It is a proxy between the app and gamescope's Wayland socket (GAMESCOPE_WAYLAND_DISPLAY) that forwards every message
// and answers these itself:
//
//  - wp_color_manager_v1: a surface described as PQ/BT.2020 is told to gamescope through gamescope_swapchain, the
//    private protocol its Vulkan layer uses, so its buffers are shown as HDR10.
//  - wp_viewporter: accepted and ignored. To gamescope a buffer is always its surface's size.
//  - --layers: gamescope ignores subsurfaces below their parent and shows HDR only on a window's main surface. The app's
//    main surface becomes a subsurface over a root of the bridge's, and the subsurface the app puts below its main
//    surface (its video) draws into that root instead.
//    While the video plays the window is redrawn at every refresh. A display with variable refresh would otherwise
//    follow the video's 24 frames a second, below what it can show evenly (GAMESCOPE_BRIDGE_NO_KEEPALIVE=1: it does).
//  - --fullscreen: the window is always fullscreen (gamescope gives it the output's size only then).
//  - --tv-scale: the app draws at the scale that makes its window 720 units high (3 on a 4K TV), told through
//    wp_fractional_scale_v1; gamescope has no scale of its own. Sizes and pointer positions change units on the way.
//  - --steam-window: an empty X11 window beside the app's. gamescope tells Steam only of X11 windows, by the shortcut
//    their process was started from; the app's own window still goes first for the screen and the input.
//
// Interfaces the bridge doesn't know are not offered to the app. Outside gamescope it only runs the command.
// GAMESCOPE_BRIDGE_DEBUG=1 logs what it does.

#include <wayland-util.h>
#include <xcb/xcb.h>

#include <algorithm>
#include <cerrno>
#include <csignal>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <deque>
#include <fcntl.h>
#include <fstream>
#include <iterator>
#include <map>
#include <memory>
#include <poll.h>
#include <string>
#include <sys/mman.h>
#include <sys/signalfd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>
#include <unordered_map>
#include <vector>

extern "C" {
#define I(n) extern const wl_interface n##_interface;
I(wl_display) I(wl_registry) I(wl_callback) I(wl_compositor) I(wl_subcompositor) I(wl_shm) I(wl_seat) I(wl_output)
I(wl_data_device_manager) I(wl_surface) I(wl_buffer) I(wl_shm_pool) I(wl_subsurface)
I(xdg_wm_base) I(zwp_linux_dmabuf_v1) I(wp_presentation) I(zwp_relative_pointer_manager_v1) I(zwp_pointer_constraints_v1)
I(wp_viewporter) I(wp_fractional_scale_manager_v1) I(wp_color_manager_v1) I(gamescope_swapchain_factory_v2) I(gamescope_swapchain) I(gamescope_control)
#undef I
}

static bool g_debug = false, g_layers = false, g_fullscreen = false, g_steamWindow = false, g_tvScale = false;
static std::string g_upstream;

static void logf(const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    std::fputs("[gamescope-bridge] ", stderr);
    std::vfprintf(stderr, fmt, ap);
    std::fputc('\n', stderr);
    va_end(ap);
}
#define DBG(...) do { if (g_debug) logf(__VA_ARGS__); } while (0)

/** The X11 window that Steam knows the app by (--steam-window), up from the app's first frame to the end. */
static xcb_connection_t* g_x = nullptr;
static void openSteamWindow(uint32_t width, uint32_t height) {
    if (!g_steamWindow || g_x) return;
    g_x = xcb_connect(nullptr, nullptr);
    if (xcb_connection_has_error(g_x)) {
        logf("no X11 display for the Steam window");
        return;
    }
    const xcb_screen_t* screen = xcb_setup_roots_iterator(xcb_get_setup(g_x)).data;
    const xcb_window_t w = xcb_generate_id(g_x);
    const uint32_t black = screen->black_pixel;
    xcb_create_window(g_x, XCB_COPY_FROM_PARENT, w, screen->root, 0, 0, static_cast<uint16_t>(width), static_cast<uint16_t>(height), 0,
        XCB_WINDOW_CLASS_INPUT_OUTPUT, screen->root_visual, XCB_CW_BACK_PIXEL, &black);
    static const char title[] = "Plezy";
    xcb_change_property(g_x, XCB_PROP_MODE_REPLACE, w, XCB_ATOM_WM_NAME, XCB_ATOM_STRING, 8, sizeof title - 1, title);
    xcb_map_window(g_x, w);
    xcb_flush(g_x);
}

// Interfaces forwarded between the app and gamescope.
static const wl_interface* const kForwarded[] = {
    &wl_compositor_interface, &wl_subcompositor_interface, &wl_shm_interface, &wl_seat_interface, &wl_output_interface,
    &wl_data_device_manager_interface, &xdg_wm_base_interface, &zwp_linux_dmabuf_v1_interface, &wp_presentation_interface,
    &zwp_relative_pointer_manager_v1_interface, &zwp_pointer_constraints_v1_interface,
};

// Globals the bridge serves itself.
constexpr uint32_t kViewporterName = 0xf0000001u, kColorManagerName = 0xf0000002u, kScaleName = 0xf0000003u;

// VkColorSpaceKHR / VkFormat values, as gamescope_swapchain takes them.
constexpr uint32_t kVkSrgb = 0, kVkHdr10Pq = 1000104008u, kVkScRgb = 1000104002u;
constexpr uint32_t kVkA2B10G10R10 = 64, kVkRgba16f = 97, kVkBgra8 = 44;

// wp_color_manager_v1 enums.
constexpr uint32_t kTfGamma22 = 2, kTfExtLinear = 5, kTfSrgb = 9, kTfPq = 11, kPrimSrgb = 1, kPrimBt2020 = 6;

/** What an image description says; [colorspace] is the VkColorSpaceKHR gamescope gets for it. */
struct Description {
    uint32_t tf = kTfSrgb, primaries = kPrimSrgb;
    int32_t prim[8] = {708000, 292000, 170000, 797000, 131000, 46000, 312700, 329000}; // r g b w, 1e-6
    uint32_t masterMin = 0, masterMax = 0, maxCll = 0, maxFall = 0; // min in 0.0001 nits
    bool scrgb = false;
    uint32_t colorspace() const {
        if (scrgb) return kVkScRgb;
        return tf == kTfPq && primaries == kPrimBt2020 ? kVkHdr10Pq : kVkSrgb;
    }
    bool operator==(const Description&) const = default;
};

/** The app's scale in 120ths (--tv-scale): its units times this are gamescope's pixels. */
static uint32_t g_scale = 120;
static uint32_t toPixels(uint32_t v) { return static_cast<uint32_t>((static_cast<int64_t>(static_cast<int32_t>(v)) * g_scale + 60) / 120); }
static uint32_t toUnits(uint32_t v) { return static_cast<uint32_t>((static_cast<int64_t>(static_cast<int32_t>(v)) * 120 + g_scale / 2) / g_scale); }

static uint64_t nowNs() {
    timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return static_cast<uint64_t>(t.tv_sec) * 1000000000ull + static_cast<uint64_t>(t.tv_nsec);
}

/** The video's frame timing, logged every 10 s: when the app gave each frame and when gamescope showed it. */
struct FrameStats {
    uint64_t start = 0, lastCommit = 0, lastShown = 0, refresh = 0, lastSerial = 0;
    uint32_t commits = 0, shown = 0, dropped = 0;
    double latencySum = 0, latencyMax = 0;
    std::map<uint64_t, uint64_t> given;           // serial -> commit time
    std::map<int, int> commitGaps, shownGaps;     // ms -> count

    static std::string list(const std::map<int, int>& m) {
        std::string out;
        for (const auto& [ms, n] : m) out += (out.empty() ? "" : " ") + std::to_string(ms) + "ms:" + std::to_string(n);
        return out;
    }
    bool vrr = false;
    uint64_t commit(uint32_t& redraws) {
        const uint64_t now = nowNs();
        if (lastCommit && now - lastCommit < 1000000000ull) commitGaps[static_cast<int>((now - lastCommit + 500000) / 1000000)]++;
        lastCommit = now;
        commits++;
        given[++lastSerial] = now;
        while (given.size() > 100) given.erase(given.begin());
        if (!start) start = now;
        if (now - start > 10000000000ull) {
            logf("video: %u frames in %.1f s, %u dropped, display %.2f Hz%s, %.0f redraws/s, shown after %.1f ms (max %.1f); given every %s; shown every %s",
                commits, static_cast<double>(now - start) / 1e9, dropped, refresh ? 1e9 / static_cast<double>(refresh) : 0.0, vrr ? " (variable)" : "",
                redraws / (static_cast<double>(now - start) / 1e9),
                shown ? latencySum / shown : 0.0, latencyMax, list(commitGaps).c_str(), list(shownGaps).c_str());
            start = now;
            commits = shown = dropped = redraws = 0;
            latencySum = latencyMax = 0;
            commitGaps.clear();
            shownGaps.clear();
        }
        return lastSerial;
    }
    void presented(uint64_t serial, uint64_t out) {
        const auto it = given.find(serial);
        if (!out) { dropped++; }
        else {
            if (lastShown && out > lastShown && out - lastShown < 1000000000ull) shownGaps[static_cast<int>((out - lastShown + 500000) / 1000000)]++;
            lastShown = out;
            shown++;
            if (it != given.end() && out > it->second) {
                const double ms = static_cast<double>(out - it->second) / 1e6;
                latencySum += ms;
                latencyMax = std::max(latencyMax, ms);
            }
        }
        if (it != given.end()) given.erase(it);
    }
};

struct Window;

/** The app's wl_surface. */
struct Surface {
    Window* window = nullptr;  // the window it is the main surface of
    Window* videoOf = nullptr; // the window whose root it draws into
    Description pending, current;
    uint32_t swapchain = 0;    // gamescope_swapchain of its real surface
    bool attached = false;     // an attach is pending
    FrameStats stats;
    uint32_t w = 0, h = 0;     // the pending (then current) buffer's size; 0: none
};

struct Obj {
    const wl_interface* iface = nullptr;
    uint32_t version = 1, cid = 0, sid = 0; // cid 0: the bridge's own; sid 0: gamescope doesn't know it
    std::shared_ptr<Surface> surface;       // wl_surface; the surface of a subsurface, xdg_surface or colour object
    std::shared_ptr<Description> desc;
    Window* window = nullptr;               // xdg_surface, xdg_toplevel
    uint32_t parentCid = 0;                 // wl_subsurface: the parent surface
    uint32_t w = 0, h = 0;                  // wl_buffer and the dmabuf params that make it
    bool paced = false;                     // a frame callback of a main surface
    bool held = false, goneWhileHeld = false;
};
using Ref = std::shared_ptr<Obj>;

/** --layers: a window of the app, whose real main surface is [root]. */
struct Window {
    uint32_t root = 0, sub = 0;      // the root wl_surface; the wl_subsurface of the app's main surface
    uint32_t mainCid = 0, videoCid = 0;
    uint32_t black = 0, blackW = 0, blackH = 0;
    std::vector<uint32_t> waiting;    // subsurfaces put below the main surface while another is the video
    Description shown;                // what gamescope takes the root's frames for
    uint32_t swapchain = 0;           // the root's gamescope_swapchain
    bool dirty = false, mapped = false, videoShown = false;
    uint64_t redrawAt = 0;            // when to have it drawn again; 0: not ([Connection::scheduleRedraw])
    uint64_t videoAt = 0, videoGap = 0; // the video's last frame, and the time between its last two
    uint64_t mainAt = 0;              // the main surface's last commit
    uint32_t redraws = 0;
};

/** One direction's outgoing bytes and file descriptors. */
struct Out {
    int fd = -1;
    std::vector<char> buf;
    size_t at = 0;
    std::deque<int> fds;
    bool pending() const { return at < buf.size(); }

    bool flush() {
        while (pending()) {
            iovec iov{buf.data() + at, std::min<size_t>(buf.size() - at, 65536)};
            msghdr m{};
            m.msg_iov = &iov;
            m.msg_iovlen = 1;
            alignas(cmsghdr) char ctl[CMSG_SPACE(sizeof(int) * 28)];
            const size_t n = std::min<size_t>(fds.size(), 28);
            if (n) {
                m.msg_control = ctl;
                m.msg_controllen = CMSG_SPACE(sizeof(int) * n);
                cmsghdr* c = CMSG_FIRSTHDR(&m);
                c->cmsg_level = SOL_SOCKET;
                c->cmsg_type = SCM_RIGHTS;
                c->cmsg_len = CMSG_LEN(sizeof(int) * n);
                for (size_t i = 0; i < n; i++) std::memcpy(CMSG_DATA(c) + i * sizeof(int), &fds[i], sizeof(int));
                // The rest needs bytes of its own to travel with.
                if (fds.size() > n) iov.iov_len = std::min<size_t>(iov.iov_len, 4);
            }
            const ssize_t r = sendmsg(fd, &m, MSG_NOSIGNAL | MSG_DONTWAIT);
            if (r < 0) {
                if (errno == EINTR) continue;
                return errno == EAGAIN;
            }
            for (size_t i = 0; i < n; i++) {
                close(fds.front());
                fds.pop_front();
            }
            at += static_cast<size_t>(r);
        }
        buf.clear();
        at = 0;
        return true;
    }
};

struct In {
    int fd = -1;
    std::vector<char> buf;
    std::deque<int> fds;

    /** False once the peer is gone. */
    bool read() {
        char data[65536];
        iovec iov{data, sizeof data};
        alignas(cmsghdr) char ctl[CMSG_SPACE(sizeof(int) * 253)];
        msghdr m{};
        m.msg_iov = &iov;
        m.msg_iovlen = 1;
        m.msg_control = ctl;
        m.msg_controllen = sizeof ctl;
        const ssize_t r = recvmsg(fd, &m, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
        if (r < 0) return errno == EAGAIN || errno == EINTR;
        if (r == 0) return false;
        for (cmsghdr* c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c)) {
            if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
            const size_t n = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            for (size_t i = 0; i < n; i++) {
                int f;
                std::memcpy(&f, CMSG_DATA(c) + i * sizeof(int), sizeof f);
                fds.push_back(f);
            }
        }
        buf.insert(buf.end(), data, data + r);
        return true;
    }
};

/** One argument of a message. */
struct Arg {
    char type = 'u';                  // i u f s o n a h
    uint32_t u = 0;
    std::string data = {};            // s (without its NUL), a
    bool null = false;                // s
    const wl_interface* iface = nullptr;
    int32_t i() const { return static_cast<int32_t>(u); }
};
using Args = std::vector<Arg>;

static Arg U(uint32_t v) { return Arg{.type = 'u', .u = v}; }
static Arg O(uint32_t v) { return Arg{.type = 'o', .u = v}; }
static Arg N(uint32_t v) { return Arg{.type = 'n', .u = v}; }
static Arg Fd(int fd) { return Arg{.type = 'h', .u = static_cast<uint32_t>(fd)}; }
static Arg Str(std::string s) { return Arg{.type = 's', .data = std::move(s)}; }

static void encode(Out& out, uint32_t id, uint32_t opcode, const Args& args) {
    const size_t start = out.buf.size();
    auto put = [&](uint32_t v) {
        const char* p = reinterpret_cast<const char*>(&v);
        out.buf.insert(out.buf.end(), p, p + 4);
    };
    put(id);
    put(0);
    for (const Arg& a : args) {
        switch (a.type) {
            case 'h': out.fds.push_back(static_cast<int>(a.u)); break;
            case 's':
            case 'a': {
                if (a.null) { put(0); break; }
                const size_t len = a.data.size() + (a.type == 's' ? 1 : 0);
                put(static_cast<uint32_t>(len));
                out.buf.insert(out.buf.end(), a.data.begin(), a.data.end());
                out.buf.resize(out.buf.size() + ((len + 3) / 4 * 4 - a.data.size()), 0);
                break;
            }
            default: put(a.u);
        }
    }
    const uint32_t head = static_cast<uint32_t>(out.buf.size() - start) << 16 | opcode;
    std::memcpy(out.buf.data() + start + 4, &head, 4);
}

/** Decodes a message's body by its signature; false when it is malformed or its file descriptors are missing. */
static bool decode(const wl_message& msg, const char* p, size_t size, std::deque<int>& fds, Args& out) {
    const char* end = p + size;
    int index = 0;
    auto get = [&](uint32_t& v) {
        if (end - p < 4) return false;
        std::memcpy(&v, p, 4);
        p += 4;
        return true;
    };
    for (const char* s = msg.signature; *s; s++) {
        if (*s == '?' || (*s >= '0' && *s <= '9')) continue;
        Arg a{.type = *s};
        a.iface = msg.types ? msg.types[index] : nullptr;
        index++;
        switch (*s) {
            case 'h':
                if (fds.empty()) return false;
                a.u = static_cast<uint32_t>(fds.front());
                fds.pop_front();
                break;
            case 's':
            case 'a': {
                uint32_t len;
                if (!get(len)) return false;
                if (len == 0) { a.null = *s == 's'; break; }
                const size_t padded = (static_cast<size_t>(len) + 3) / 4 * 4;
                if (static_cast<size_t>(end - p) < padded) return false;
                a.data.assign(p, *s == 's' ? len - 1 : len);
                p += padded;
                break;
            }
            default:
                if (!get(a.u)) return false;
        }
        out.push_back(std::move(a));
    }
    return true;
}

static int opcodeOf(const wl_interface& i, const char* name) {
    for (int n = 0; n < i.method_count; n++) if (!std::strcmp(i.methods[n].name, name)) return n;
    logf("no request %s.%s", i.name, name);
    std::abort();
}
static int eventOf(const wl_interface& i, const char* name) {
    for (int n = 0; n < i.event_count; n++) if (!std::strcmp(i.events[n].name, name)) return n;
    logf("no event %s.%s", i.name, name);
    std::abort();
}

/** The output's HDR peak from its EDID's HDR static metadata (gamescope's patched copy), in nits; 0: unknown. */
static uint32_t edidPeak() {
    const char* path = std::getenv("GAMESCOPE_PATCHED_EDID_FILE");
    if (!path) return 0;
    std::ifstream f(path, std::ios::binary);
    std::vector<uint8_t> e((std::istreambuf_iterator<char>(f)), {});
    for (size_t ext = 128; ext + 128 <= e.size(); ext += 128) {
        if (e[ext] != 0x02) continue;
        for (size_t at = ext + 4, end = ext + std::min<size_t>(e[ext + 2], 127); at < end;) {
            const size_t len = e[at] & 0x1f;
            // Extended tag 6: HDR static metadata; byte 4 is the desired maximum luminance, 50 * 2^(v/32).
            if (e[at] >> 5 == 7 && len >= 4 && e[at + 1] == 6 && at + 4 < end && e[at + 4]) {
                return static_cast<uint32_t>(50.0 * __builtin_exp2(e[at + 4] / 32.0));
            }
            at += len + 1;
        }
    }
    return 0;
}

class Connection {
public:
    In cin, sin;
    Out cout, sout;

    Connection(int client, int server) {
        for (int fd : {client, server}) fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
        cin.fd = cout.fd = client;
        sin.fd = sout.fd = server;
        auto display = std::make_shared<Obj>();
        display->iface = &wl_display_interface;
        display->cid = display->sid = 1;
        byCid[1] = bySid[1] = display;
        // The bridge's own view of gamescope's globals; the app is served once they are bound ([ready]).
        registry = own(&wl_registry_interface, 1);
        toServer(1, wl_display_interface, "get_registry", {N(registry)});
        sync = own(&wl_callback_interface, 1);
        toServer(1, wl_display_interface, "sync", {N(sync)});
    }

    ~Connection() {
        for (int f : cin.fds) close(f);
        for (int f : sin.fds) close(f);
        for (int f : cout.fds) close(f);
        for (int f : sout.fds) close(f);
        close(cin.fd);
        close(sin.fd);
    }

    bool ready = false;

    bool fromServer() {
        if (!sin.read()) return false;
        return parse(sin, false);
    }
    bool fromClient() {
        if (!cin.read()) return false;
        return !ready || parse(cin, true);
    }
    bool flush() { return cout.flush() && sout.flush(); }

private:
    std::unordered_map<uint32_t, Ref> byCid, bySid;
    std::vector<uint32_t> freeSids;
    uint32_t nextSid = 2;
    std::vector<std::unique_ptr<Window>> windows;
    uint32_t registry = 0, sync = 0, compositor = 0, subcompositor = 0, shm = 0, factory = 0, control = 0;
    bool hdrDisplay = false;
    uint64_t refreshNs = 0;
    uint64_t frameDoneAt = 0; // when the app's main surface was last told to draw
    struct Held { uint64_t at; Ref callback; Args args; };
    std::deque<Held> held;    // frame callbacks told later ([paced])
    bool timing = false; // gamescope reports when it shows a frame (gamescope_swapchain 2)
    uint32_t nextIdentity = 1;

    // ---- objects ----

    uint32_t newSid() {
        if (freeSids.empty()) return nextSid++;
        const uint32_t s = freeSids.back();
        freeSids.pop_back();
        return s;
    }

    uint32_t own(const wl_interface* iface, uint32_t version) {
        auto o = std::make_shared<Obj>();
        o->iface = iface;
        o->version = version;
        o->sid = newSid();
        bySid[o->sid] = o;
        return o->sid;
    }

    Ref client(uint32_t cid) {
        const auto it = byCid.find(cid);
        return it == byCid.end() ? nullptr : it->second;
    }

    /** An object of the app's that gamescope doesn't know. */
    Ref local(uint32_t cid, const wl_interface* iface, uint32_t version) {
        auto o = std::make_shared<Obj>();
        o->iface = iface;
        o->version = version;
        o->cid = cid;
        byCid[cid] = o;
        return o;
    }

    void toServer(uint32_t sid, const wl_interface& iface, const char* request, const Args& args) {
        encode(sout, sid, static_cast<uint32_t>(opcodeOf(iface, request)), args);
    }
    void toClient(const Ref& o, const char* event, const Args& args) {
        encode(cout, o->cid, static_cast<uint32_t>(eventOf(*o->iface, event)), args);
    }
    /** The app's [o] is gone: its id may be used again. */
    void deleteId(const Ref& o) {
        const uint32_t cid = o->cid;
        byCid.erase(cid);
        if (cid < 0xff000000u) encode(cout, 1, 1, {U(cid)});
    }

    // ---- messages ----

    bool parse(In& in, bool request) {
        size_t at = 0;
        bool ok = true;
        while (ok && in.buf.size() - at >= 8 && (!request || ready)) {
            uint32_t id, head;
            std::memcpy(&id, in.buf.data() + at, 4);
            std::memcpy(&head, in.buf.data() + at + 4, 4);
            const size_t size = head >> 16;
            const uint32_t opcode = head & 0xffff;
            if (size < 8) { ok = false; break; }
            if (in.buf.size() - at < size) break;
            auto& map = request ? byCid : bySid;
            const auto it = map.find(id);
            if (it == map.end()) {
                logf("%s for unknown object %u", request ? "request" : "event", id);
                ok = false;
                break;
            }
            const Ref o = it->second;
            const int count = request ? o->iface->method_count : o->iface->event_count;
            if (static_cast<int>(opcode) >= count) { ok = false; break; }
            const wl_message& msg = (request ? o->iface->methods : o->iface->events)[opcode];
            Args args;
            if (!decode(msg, in.buf.data() + at + 8, size - 8, in.fds, args)) {
                logf("malformed %s.%s", o->iface->name, msg.name);
                ok = false;
                break;
            }
            if (request) onRequest(o, opcode, msg.name, args);
            else onEvent(o, opcode, msg.name, args);
            at += size;
        }
        in.buf.erase(in.buf.begin(), in.buf.begin() + static_cast<long>(at));
        return ok;
    }

    /** Forwards the app's request with its object ids changed to gamescope's; returns the object it makes. */
    Ref forward(const Ref& o, uint32_t opcode, Args args) {
        Ref made;
        for (Arg& a : args) {
            if (a.type == 'o' && a.u) {
                const Ref t = client(a.u);
                a.u = t ? t->sid : 0;
            } else if (a.type == 'n') {
                made = std::make_shared<Obj>();
                made->iface = a.iface;
                made->version = o->version;
                made->cid = a.u;
                made->sid = newSid();
                byCid[made->cid] = made;
                bySid[made->sid] = made;
                a.u = made->sid;
            }
        }
        encode(sout, o->sid, opcode, args);
        return made;
    }

    static bool is(const Ref& o, const wl_interface& i) { return o->iface == &i || !std::strcmp(o->iface->name, i.name); }
    static bool is(const Ref& o, const char* name) { return !std::strcmp(o->iface->name, name); }

    void onRequest(const Ref& o, uint32_t opcode, const char* name, Args& a) {
        auto req = [&](const char* n) { return !std::strcmp(name, n); };
        if (is(o, wl_registry_interface)) return bind(o, a);
        if (o->sid == 0) return emulated(o, name, a);
        if (is(o, wl_surface_interface)) return surfaceRequest(o, opcode, name, a);

        if (o->iface == &wl_display_interface && req("get_registry")) {
            forward(o, opcode, a);
            const Ref r = client(a[0].u);
            toClient(r, "global", {U(kViewporterName), Str("wp_viewporter"), U(1)});
            if (g_tvScale) toClient(r, "global", {U(kScaleName), Str("wp_fractional_scale_manager_v1"), U(1)});
            if (factory) toClient(r, "global", {U(kColorManagerName), Str("wp_color_manager_v1"), U(1)});
            return;
        }
        if (is(o, wl_compositor_interface) && req("create_surface")) {
            forward(o, opcode, a)->surface = std::make_shared<Surface>();
            return;
        }
        if (is(o, wl_shm_pool_interface) && req("create_buffer")) {
            const Ref b = forward(o, opcode, a);
            b->w = a[2].u;
            b->h = a[3].u;
            return;
        }
        if (is(o, "zwp_linux_buffer_params_v1") && (req("create_immed") || req("create"))) {
            const bool immed = req("create_immed");
            o->w = a[immed ? 1 : 0].u;
            o->h = a[immed ? 2 : 1].u;
            if (const Ref b = forward(o, opcode, a)) {
                b->w = o->w;
                b->h = o->h;
            }
            return;
        }
        if (g_scale != 120 && ((is(o, "xdg_surface") && req("set_window_geometry")) || (is(o, "xdg_toplevel") && (req("set_min_size") || req("set_max_size"))))) {
            for (Arg& x : a) x.u = toPixels(x.u);
        }
        if (g_layers && layered(o, opcode, name, a)) return;
        const Ref made = forward(o, opcode, a);
        if (g_fullscreen && is(o, "xdg_surface") && req("get_toplevel")) {
            encode(sout, made->sid, static_cast<uint32_t>(opcodeOf(*made->iface, "set_fullscreen")), {O(0)});
        }
    }

    void bind(const Ref& o, Args& a) {
        // name, interface, version, new id
        const uint32_t name = a[0].u, version = a[2].u, cid = a[3].u;
        if (name == kViewporterName) {
            local(cid, &wp_viewporter_interface, version);
            return;
        }
        if (name == kScaleName) {
            local(cid, &wp_fractional_scale_manager_v1_interface, version);
            return;
        }
        if (name == kColorManagerName) {
            const Ref m = local(cid, &wp_color_manager_v1_interface, version);
            toClient(m, "supported_intent", {U(0)});                                    // perceptual
            for (uint32_t f : {1u, 2u, 4u, 5u, 7u}) toClient(m, "supported_feature", {U(f)}); // parametric, set_primaries, set_luminances, mastering, scRGB
            for (uint32_t t : {kTfGamma22, kTfSrgb, kTfPq}) toClient(m, "supported_tf_named", {U(t)});
            for (uint32_t p : {kPrimSrgb, kPrimBt2020}) toClient(m, "supported_primaries_named", {U(p)});
            toClient(m, "done", {});
            return;
        }
        const wl_interface* iface = nullptr;
        for (const wl_interface* k : kForwarded) if (a[1].data == k->name) iface = k;
        if (!iface) {
            logf("the app bound %s, which wasn't offered", a[1].data.c_str());
            return;
        }
        a[3].iface = iface;
        forward(o, 0, a)->version = version;
    }

    // ---- surfaces ----

    void surfaceRequest(const Ref& o, uint32_t opcode, const char* name, Args& a) {
        auto req = [&](const char* n) { return !std::strcmp(name, n); };
        Surface& s = *o->surface;
        Window* const video = s.videoOf;
        if (req("destroy")) {
            if (video) {
                // The root stays; the app's object goes.
                video->videoCid = 0;
                video->videoShown = false;
                video->videoAt = video->redrawAt = 0;
                // The root's colour space stays the last video's until the next one's first frame says its own.
                video->shown = s.current;
                video->swapchain = s.swapchain;
                showBlack(*video);
                deleteId(o);
                while (!video->videoCid && !video->waiting.empty()) {
                    const Ref next = client(video->waiting.front());
                    video->waiting.erase(video->waiting.begin());
                    if (next && next->iface == o->iface && next->surface) becomeVideo(*video, next);
                }
                return;
            }
            if (s.swapchain) toServer(s.swapchain, gamescope_swapchain_interface, "destroy", {});
            Window* const w = s.window;
            if (w) {
                if (const Ref v = client(w->videoCid)) v->surface->videoOf = nullptr;
                toServer(w->sub, wl_subsurface_interface, "destroy", {});
            }
            forward(o, opcode, a);
            if (w) {
                if (w->swapchain && !w->videoCid) toServer(w->swapchain, gamescope_swapchain_interface, "destroy", {});
                toServer(w->root, wl_surface_interface, "destroy", {});
                if (w->black) toServer(w->black, wl_buffer_interface, "destroy", {});
                std::erase_if(windows, [&](const auto& p) { return p.get() == w; });
            }
            s.window = nullptr;
            return;
        }
        if (req("attach")) {
            const Ref b = client(a[0].u);
            s.attached = true;
            s.w = b ? b->w : 0;
            s.h = b ? b->h : 0;
            if (video) {
                video->videoShown = b != nullptr;
                if (!b) return; // the commit shows black
            }
        }
        if (g_scale != 120 && req("damage")) {
            a[0].u = a[1].u = 0;
            a[2].u = a[3].u = INT32_MAX;
        }
        if (video && (req("set_input_region") || req("set_opaque_region"))) return;
        if (req("commit")) {
            if (!(s.pending == s.current)) describe(o);
            if (video && s.attached && !video->videoShown) {
                s.attached = false;
                showBlack(*video);
                return;
            }
            if (video && s.attached && timing) {
                const uint64_t serial = s.stats.commit(video->redraws);
                swapchainOf(o);
                toServer(s.swapchain, gamescope_swapchain_interface, "set_present_timing",
                    {U(static_cast<uint32_t>(serial >> 32)), U(static_cast<uint32_t>(serial)), U(0), U(0), U(0)});
            }
            forward(o, opcode, a);
            if (s.window) mainCommitted(*s.window, s);
            const bool frame = video && s.attached;
            s.attached = false;
            if (frame) {
                const uint64_t now = nowNs();
                video->videoGap = video->videoAt ? now - video->videoAt : 0;
                video->videoAt = now;
                scheduleRedraw(*video);
            } else if (s.window) {
                s.window->mainAt = nowNs();
                scheduleRedraw(*s.window);
            }
            return;
        }
        const Ref made = forward(o, opcode, a);
        if (s.window && made) made->paced = true; // wl_surface.frame
    }

    /** [o]'s gamescope_swapchain, made when first needed. */
    void swapchainOf(const Ref& o) {
        Surface& s = *o->surface;
        if (s.swapchain) return;
        s.swapchain = own(&gamescope_swapchain_interface, timing ? 2 : 1);
        bySid[s.swapchain]->surface = o->surface;
        toServer(factory, gamescope_swapchain_factory_v2_interface, timing ? "create_swapchain_with_timing" : "create_swapchain", {O(o->sid), N(s.swapchain)});
    }

    /** Tells gamescope the colour space of [o]'s frames from its next commit on. */
    void describe(const Ref& o) {
        Surface& s = *o->surface;
        const Description& d = s.pending;
        if (d.colorspace() != s.current.colorspace() || d.colorspace() != kVkSrgb) {
            swapchainOf(o);
            const uint32_t cs = d.colorspace();
            toServer(s.swapchain, gamescope_swapchain_interface, "swapchain_feedback",
                {U(3), U(cs == kVkHdr10Pq ? kVkA2B10G10R10 : cs == kVkScRgb ? kVkRgba16f : kVkBgra8), U(cs), U(1), U(1), U(1), Str("gamescope-bridge")});
            if (cs == kVkHdr10Pq) {
                // 0.00002 units; gamescope drops metadata without MaxCLL and MaxFALL, which then stays unknown.
                auto xy = [&](int n) { return U(static_cast<uint32_t>(d.prim[n] / 20)); };
                const uint32_t peak = d.masterMax ? d.masterMax : 1000;
                toServer(s.swapchain, gamescope_swapchain_interface, "set_hdr_metadata",
                    {xy(0), xy(1), xy(2), xy(3), xy(4), xy(5), xy(6), xy(7), U(peak), U(std::min<uint32_t>(d.masterMin, 65535)),
                     U(d.maxCll ? d.maxCll : peak), U(d.maxFall ? d.maxFall : std::min<uint32_t>(400, peak))});
            }
            logf("surface %u: %s (mastering %u nits, MaxCLL %u, MaxFALL %u)", o->cid,
                cs == kVkHdr10Pq ? "HDR10" : cs == kVkScRgb ? "scRGB" : "SDR", d.masterMax, d.maxCll, d.maxFall);
        }
        s.current = d;
    }

    // ---- --layers ----

    bool layered(const Ref& o, uint32_t opcode, const char* name, Args& a) {
        auto req = [&](const char* n) { return !std::strcmp(name, n); };
        if (is(o, xdg_wm_base_interface) && req("get_xdg_surface")) {
            const Ref main = client(a[1].u);
            Surface& s = *main->surface;
            if (!s.window) {
                auto w = std::make_unique<Window>();
                w->mainCid = main->cid;
                w->root = own(&wl_surface_interface, 1);
                toServer(compositor, wl_compositor_interface, "create_surface", {N(w->root)});
                w->sub = own(&wl_subsurface_interface, 1);
                toServer(subcompositor, wl_subcompositor_interface, "get_subsurface", {N(w->sub), O(main->sid), O(w->root)});
                toServer(w->sub, wl_subsurface_interface, "set_desync", {});
                // What gamescope says about the root (input, outputs) is about the app's main surface.
                Obj& root = *bySid[w->root];
                root.cid = main->cid;
                root.window = w.get();
                s.window = w.get();
                windows.push_back(std::move(w));
                DBG("window: main surface %u over root", main->cid);
            }
            const uint32_t cid = a[1].u;
            // The role goes to the root.
            auto x = std::make_shared<Obj>();
            x->iface = a[0].iface;
            x->version = o->version;
            x->cid = a[0].u;
            x->sid = newSid();
            x->window = client(cid)->surface->window;
            byCid[x->cid] = bySid[x->sid] = x;
            encode(sout, o->sid, opcode, {N(x->sid), O(x->window->root)});
            x->window->dirty = true;
            return true;
        }
        if (is(o, "xdg_surface") && o->window) {
            o->window->dirty = true;
            const Ref made = forward(o, opcode, a);
            if (made) made->window = o->window;
            if (g_fullscreen && req("get_toplevel")) {
                encode(sout, made->sid, static_cast<uint32_t>(opcodeOf(*made->iface, "set_fullscreen")), {O(0)});
            }
            return true;
        }
        if (is(o, "xdg_toplevel") && o->window) {
            if (g_fullscreen && (req("unset_fullscreen") || req("set_minimized") || req("unset_maximized") || req("set_maximized"))) return true;
            o->window->dirty = true;
            forward(o, opcode, a);
            return true;
        }
        if (is(o, wl_subcompositor_interface) && req("get_subsurface")) {
            const uint32_t surface = a[1].u, parent = a[2].u;
            const Ref made = forward(o, opcode, a);
            made->surface = client(surface)->surface;
            made->parentCid = parent;
            made->w = surface; // the app's id of the surface itself
            return true;
        }
        if (is(o, wl_subsurface_interface) && req("place_below") && a[0].u == o->parentCid) {
            const Ref parent = client(o->parentCid), video = client(o->w);
            Window* const w = parent && parent->surface ? parent->surface->window : nullptr;
            if (!w || !video) return false;
            // Its place is the root's; the subsurface it had goes with its own real surface.
            toServer(o->sid, wl_subsurface_interface, "destroy", {});
            bySid[o->sid] = anonymous(o->iface);
            o->sid = 0;
            if (w->videoCid) w->waiting.push_back(video->cid);
            else becomeVideo(*w, video);
            return true;
        }
        return false;
    }

    /** The app's surface [video] draws into the root from now on: its own real surface goes. */
    void becomeVideo(Window& w, const Ref& video) {
        Surface& s = *video->surface;
        if (s.swapchain) toServer(s.swapchain, gamescope_swapchain_interface, "destroy", {});
        toServer(video->sid, wl_surface_interface, "destroy", {});
        bySid[video->sid] = anonymous(video->iface);
        video->sid = w.root;
        s.videoOf = &w;
        s.current = w.shown;
        s.swapchain = w.swapchain;
        if (s.swapchain) bySid[s.swapchain]->surface = video->surface;
        w.videoCid = video->cid;
        DBG("window: surface %u is the video", video->cid);
    }

    static Ref anonymous(const wl_interface* iface) {
        auto o = std::make_shared<Obj>();
        o->iface = iface;
        return o;
    }

    /** The app committed its main surface: the root commits what depends on it (the role's state, the size). */
    void mainCommitted(Window& w, const Surface& s) {
        if (s.attached && s.w == 0) {
            if (w.mapped) {
                toServer(w.root, wl_surface_interface, "attach", {O(0), U(0), U(0)});
                toServer(w.root, wl_surface_interface, "commit", {});
            }
            w.mapped = w.dirty = false;
            return;
        }
        if (s.w && s.h && (!w.mapped || (!w.videoShown && (w.blackW != s.w || w.blackH != s.h)))) {
            makeBlack(w, s.w, s.h);
            w.mapped = true;
            openSteamWindow(s.w, s.h);
            if (!w.videoShown) {
                attachBlack(w);
                w.dirty = true;
            }
        }
        if (w.dirty) toServer(w.root, wl_surface_interface, "commit", {});
        w.dirty = false;
    }

    /** The display's shortest refresh cycle. */
    uint64_t period() const { return refreshNs ? refreshNs : 1000000000ull / 120; }

    /**
     * Schedules the window's next redraw, one refresh after its last commit, until the next video frame is due: that one
     * then finds the display free and shows at once. A redraw is a commit of the main surface with nothing new, which
     * gamescope paints for.
     */
    void scheduleRedraw(Window& w) {
        static const bool off = std::getenv("GAMESCOPE_BRIDGE_NO_KEEPALIVE") != nullptr;
        w.redrawAt = 0;
        if (off || !w.mapped || !w.videoShown || !w.videoAt) return;
        const uint64_t at = std::max(w.videoAt, w.mainAt) + period();
        const uint64_t gap = std::min<uint64_t>(w.videoGap, 100000000ull);
        // No frame since long: paused, or the next one is late; the display may idle after a while.
        if (at > w.videoAt + 500000000ull) return;
        const bool nearNext = at < w.videoAt + gap && at + period() * 9 / 10 > w.videoAt + gap;
        w.redrawAt = nearNext ? w.videoAt + gap + period() : at;
    }

    void redraw(Window& w, uint64_t now) {
        const Ref main = client(w.mainCid);
        if (!main) { w.redrawAt = 0; return; }
        w.mainAt = now;
        // Not between the app's attach and its commit, which draws by itself.
        if (!main->surface->attached) {
            toServer(main->sid, wl_surface_interface, "commit", {});
            w.redraws++;
        }
        scheduleRedraw(w);
    }

    void showBlack(Window& w) {
        if (!w.mapped) return;
        const Ref main = client(w.mainCid);
        if (main && main->surface->w) makeBlack(w, main->surface->w, main->surface->h);
        attachBlack(w);
        toServer(w.root, wl_surface_interface, "commit", {});
    }

    void attachBlack(Window& w) {
        toServer(w.root, wl_surface_interface, "attach", {O(w.black), U(0), U(0)});
        toServer(w.root, wl_surface_interface, "damage", {U(0), U(0), U(w.blackW), U(w.blackH)});
    }

    /** An opaque black buffer of the window's size: gamescope scales a window by its root's size. */
    void makeBlack(Window& w, uint32_t width, uint32_t height) {
        if (w.black && w.blackW == width && w.blackH == height) return;
        if (w.black) toServer(w.black, wl_buffer_interface, "destroy", {});
        const uint32_t size = width * height * 4;
        const int fd = memfd_create("gamescope-bridge", MFD_CLOEXEC);
        if (fd < 0 || ftruncate(fd, size) < 0) logf("no memory for a black frame: %s", std::strerror(errno));
        const uint32_t pool = own(&wl_shm_pool_interface, 1);
        toServer(shm, wl_shm_interface, "create_pool", {N(pool), Fd(fd), U(size)});
        w.black = own(&wl_buffer_interface, 1);
        toServer(pool, wl_shm_pool_interface, "create_buffer", {N(w.black), U(0), U(width), U(height), U(width * 4), U(1)}); // XRGB8888
        toServer(pool, wl_shm_pool_interface, "destroy", {});
        w.blackW = width;
        w.blackH = height;
    }

    // ---- objects gamescope doesn't know ----

    void emulated(const Ref& o, const char* name, Args& a) {
        auto req = [&](const char* n) { return !std::strcmp(name, n); };
        if (req("destroy")) {
            if (is(o, "wp_color_management_surface_v1")) o->surface->pending = {};
            return deleteId(o);
        }
        if (is(o, wp_viewporter_interface)) {
            local(a[0].u, a[0].iface, o->version);
            return;
        }
        if (is(o, wp_fractional_scale_manager_v1_interface)) {
            toClient(local(a[0].u, a[0].iface, o->version), "preferred_scale", {U(g_scale)});
            return;
        }
        if (is(o, wp_color_manager_v1_interface)) {
            const Ref made = local(a[0].u, a[0].iface, o->version);
            if (req("get_surface") || req("get_surface_feedback")) {
                made->surface = client(a[1].u)->surface;
            } else if (req("create_parametric_creator")) {
                made->desc = std::make_shared<Description>();
            } else if (req("create_windows_scrgb")) {
                made->desc = std::make_shared<Description>();
                made->desc->scrgb = true;
                toClient(made, "ready", {U(nextIdentity++)});
            }
            return;
        }
        if (is(o, "wp_color_management_surface_v1")) {
            if (req("set_image_description")) {
                if (const Ref d = client(a[0].u); d && d->desc) o->surface->pending = *d->desc;
            } else if (req("unset_image_description")) {
                o->surface->pending = {};
            }
            return;
        }
        if (is(o, "wp_color_management_surface_feedback_v1") || is(o, "wp_color_management_output_v1")) {
            // The output's description: PQ/BT.2020 with its peak when it is an HDR one.
            const Ref d = local(a[0].u, a[0].iface, o->version);
            d->desc = std::make_shared<Description>();
            if (hdrDisplay) {
                d->desc->tf = kTfPq;
                d->desc->primaries = kPrimBt2020;
            }
            toClient(d, "ready", {U(hdrDisplay ? 0xfffffffeu : 0xfffffffdu)});
            return;
        }
        if (is(o, "wp_image_description_creator_params_v1")) {
            Description& d = *o->desc;
            if (req("create")) {
                const Ref made = local(a[0].u, a[0].iface, o->version);
                made->desc = o->desc;
                toClient(made, "ready", {U(nextIdentity++)});
                deleteId(o);
            } else if (req("set_tf_named")) {
                d.tf = a[0].u;
            } else if (req("set_primaries_named")) {
                d.primaries = a[0].u;
            } else if (req("set_mastering_display_primaries")) {
                for (int n = 0; n < 8; n++) d.prim[n] = a[static_cast<size_t>(n)].i();
            } else if (req("set_mastering_luminance")) {
                d.masterMin = a[0].u;
                d.masterMax = a[1].u;
            } else if (req("set_max_cll")) {
                d.maxCll = a[0].u;
            } else if (req("set_max_fall")) {
                d.maxFall = a[0].u;
            }
            return;
        }
        if (is(o, "wp_image_description_v1") && req("get_information")) {
            const Ref info = local(a[0].u, a[0].iface, o->version);
            const bool hdr = o->desc->tf == kTfPq;
            static const uint32_t edid = edidPeak();
            const uint32_t peak = hdr ? (edid ? edid : 1000) : 80, reference = hdr ? 203 : 80;
            static const int32_t srgb[8] = {640000, 330000, 300000, 600000, 150000, 60000, 312700, 329000};
            Args prim;
            const Description bt2020;
            for (int n = 0; n < 8; n++) prim.push_back(U(static_cast<uint32_t>(hdr ? bt2020.prim[n] : srgb[n])));
            toClient(info, "primaries", prim);
            toClient(info, "primaries_named", {U(o->desc->primaries)});
            toClient(info, "tf_named", {U(o->desc->tf)});
            toClient(info, "luminances", {U(hdr ? 50 : 2000), U(hdr ? 10000 : 80), U(reference)});
            toClient(info, "target_primaries", prim);
            toClient(info, "target_luminance", {U(hdr ? 50 : 2000), U(peak)});
            toClient(info, "done", {});
            deleteId(info);
            return;
        }
        // wp_viewport's geometry, and a video subsurface's position and order: nothing to do.
    }

    // ---- events ----

    void onEvent(const Ref& o, uint32_t opcode, const char* name, Args& a) {
        auto ev = [&](const char* n) { return !std::strcmp(name, n); };
        if (o->sid == 1) {
            if (ev("delete_id")) {
                const uint32_t sid = a[0].u;
                const auto it = bySid.find(sid);
                if (it == bySid.end()) return;
                const Ref gone = it->second;
                bySid.erase(it);
                freeSids.push_back(sid);
                // The root of a window carries its main surface's id without being it.
                if (gone->held) gone->goneWhileHeld = true;
                else if (gone->cid && client(gone->cid) == gone) deleteId(gone);
                return;
            }
            // error: object, code, message
            const auto it = bySid.find(a[0].u);
            logf("gamescope: protocol error on %s: %u: %s", it == bySid.end() ? "?" : it->second->iface->name, a[1].u, a[2].data.c_str());
            encode(cout, 1, 0, {O(it != bySid.end() && it->second->cid ? it->second->cid : 1), a[1], a[2]});
            return;
        }
        if (o->cid == 0) {
            ownEvent(o, name, a);
            for (const Arg& x : a) if (x.type == 'h') close(static_cast<int>(x.u));
            return;
        }
        if (is(o, wl_registry_interface) && ev("global")) {
            const bool known = std::any_of(std::begin(kForwarded), std::end(kForwarded), [&](const wl_interface* k) {
                if (a[1].data != k->name) return false;
                a[2].u = std::min<uint32_t>(a[2].u, static_cast<uint32_t>(k->version));
                return true;
            });
            if (!known) return;
        }
        if (o->paced && paced(o, a)) return;
        if (g_tvScale) rescale(o, name, a);
        for (Arg& x : a) {
            if (x.type == 'o' && x.u) {
                const auto it = bySid.find(x.u);
                x.u = it == bySid.end() ? 0 : it->second->cid;
            } else if (x.type == 'n') {
                // Ids gamescope makes are the same on both sides.
                auto made = std::make_shared<Obj>();
                made->iface = x.iface;
                made->version = o->version;
                made->cid = made->sid = x.u;
                if (is(o, "zwp_linux_buffer_params_v1")) {
                    made->w = o->w;
                    made->h = o->h;
                }
                byCid[x.u] = bySid[x.u] = made;
            }
        }
        encode(cout, o->cid, opcode, a);
        // The video shares the root with the main surface, and is on the same outputs.
        if (o->window && is(o, wl_surface_interface) && o->window->videoCid) encode(cout, o->window->videoCid, opcode, a);
    }

    /**
     * With variable refresh gamescope answers frame callbacks at once, and an app that draws on each would draw without
     * end. The main surface's come at most once a refresh. True: [o]'s is told later.
     */
    bool paced(const Ref& o, const Args& a) {
        const uint64_t now = nowNs(), due = std::max(now, frameDoneAt + period());
        // A display that paces them itself is left alone, its jitter included.
        if (due <= now + period() / 4 && held.empty()) {
            frameDoneAt = now;
            return false;
        }
        frameDoneAt = due;
        o->held = true;
        held.push_back({due, o, a});
        return true;
    }

    /** Changes the sizes and positions gamescope sends from its pixels to the app's units, at the window's scale. */
    void rescale(const Ref& o, const char* name, Args& a) {
        auto ev = [&](const char* n) { return !std::strcmp(name, n); };
        if (is(o, "xdg_toplevel") && (ev("configure") || ev("configure_bounds"))) {
            if (ev("configure") && a[1].u) {
                // In quarters, so the app's units and gamescope's pixels convert back and forth exactly at common sizes.
                const uint32_t scale = std::max(120u, (a[1].u * 4 + 360) / 720 * 30);
                if (scale != g_scale) {
                    g_scale = scale;
                    logf("scale %.2f for %ux%u", scale / 120.0, a[0].u, a[1].u);
                    for (const auto& [cid, x] : byCid) if (is(x, "wp_fractional_scale_v1")) toClient(x, "preferred_scale", {U(scale)});
                }
            }
            a[0].u = toUnits(a[0].u);
            a[1].u = toUnits(a[1].u);
        } else if (is(o, "wl_pointer") && (ev("enter") || ev("motion") || ev("axis"))) {
            for (Arg& x : a) if (x.type == 'f') x.u = toUnits(x.u);
        } else if (is(o, "wl_touch") && (ev("down") || ev("motion"))) {
            for (Arg& x : a) if (x.type == 'f') x.u = toUnits(x.u);
        }
    }

    void ownEvent(const Ref& o, const char* name, Args& a) {
        auto ev = [&](const char* n) { return !std::strcmp(name, n); };
        if (o->sid == registry && ev("global")) {
            auto take = [&](const wl_interface& i, uint32_t& slot, uint32_t max) {
                if (slot || a[1].data != i.name) return;
                const uint32_t v = std::min({a[2].u, max, static_cast<uint32_t>(i.version)});
                slot = own(&i, v);
                toServer(registry, wl_registry_interface, "bind", {a[0], Str(i.name), U(v), N(slot)});
            };
            take(wl_compositor_interface, compositor, 6);
            take(wl_subcompositor_interface, subcompositor, 1);
            take(wl_shm_interface, shm, 1);
            if (!factory && a[1].data == gamescope_swapchain_factory_v2_interface.name) timing = a[2].u >= 2;
            take(gamescope_swapchain_factory_v2_interface, factory, 2);
            take(gamescope_control_interface, control, 2);
        } else if (o->sid == sync && ev("done")) {
            // Twice: the globals, then what they say about themselves.
            if (!synced) {
                synced = true;
                sync = own(&wl_callback_interface, 1);
                toServer(1, wl_display_interface, "sync", {N(sync)});
                return;
            }
            ready = true;
            // For tests in a gamescope whose output isn't an HDR one (its headless backend).
            if (std::getenv("GAMESCOPE_BRIDGE_FORCE_HDR")) hdrDisplay = true;
            DBG("connected: HDR protocol %s, HDR display %s", factory ? "yes" : "no", hdrDisplay ? "yes" : "no");
            readyToParse = true;
        } else if (is(o, gamescope_swapchain_interface) && o->surface) {
            auto u64 = [&](size_t i) { return static_cast<uint64_t>(a[i].u) << 32 | a[i + 1].u; };
            if (ev("present_timing")) o->surface->stats.presented(u64(0), u64(6));
            else if (ev("refresh_cycle")) refreshNs = o->surface->stats.refresh = u64(0);
            else if (ev("timing_properties")) o->surface->stats.vrr = u64(2) == UINT64_MAX;
        } else if (o->sid == control && ev("active_display_info")) {
            hdrDisplay = a[3].u & 2;
        }
    }

public:
    bool synced = false, readyToParse = false;

    /** The earliest time [timers] has something to do; UINT64_MAX: nothing. */
    uint64_t nextTimer() const {
        uint64_t at = held.empty() ? UINT64_MAX : held.front().at;
        for (const auto& w : windows) if (w->redrawAt) at = std::min(at, w->redrawAt);
        return at;
    }
    void timers() {
        const uint64_t now = nowNs();
        while (!held.empty() && held.front().at <= now) {
            const Held h = held.front();
            held.pop_front();
            h.callback->held = false;
            encode(cout, h.callback->cid, 0, h.args);
            if (h.callback->goneWhileHeld) deleteId(h.callback);
        }
        for (const auto& w : windows) if (w->redrawAt && w->redrawAt <= now) redraw(*w, now);
    }

    /** What the app sent before gamescope had answered. */
    bool backlog() {
        if (!readyToParse) return true;
        readyToParse = false;
        return parse(cin, true);
    }
};

static int connectUpstream() {
    const char* dir = std::getenv("XDG_RUNTIME_DIR");
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    const std::string path = g_upstream[0] == '/' ? g_upstream : std::string(dir ? dir : "") + "/" + g_upstream;
    if (path.size() >= sizeof addr.sun_path) return -1;
    std::strcpy(addr.sun_path, path.c_str());
    const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd >= 0 && connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof addr) == 0) return fd;
    logf("can't connect to %s: %s", path.c_str(), std::strerror(errno));
    if (fd >= 0) close(fd);
    return -1;
}

int main(int argc, char** argv) {
    int at = 1;
    for (; at < argc && argv[at][0] == '-'; at++) {
        const std::string opt = argv[at];
        if (opt == "--") { at++; break; }
        if (opt == "--layers") g_layers = true;
        else if (opt == "--fullscreen") g_fullscreen = true;
        else if (opt == "--tv-scale") g_tvScale = true;
        else if (opt == "--steam-window") g_steamWindow = true;
        else {
            std::fprintf(stderr, "usage: gamescope-bridge [--layers] [--fullscreen] [--tv-scale] [--steam-window] -- command [args...]\n");
            return 2;
        }
    }
    if (at >= argc) return 2;
    g_debug = std::getenv("GAMESCOPE_BRIDGE_DEBUG") != nullptr;
    const char* upstream = std::getenv("GAMESCOPE_WAYLAND_DISPLAY");
    const char* dir = std::getenv("XDG_RUNTIME_DIR");
    if (!upstream || !*upstream || !dir) {
        // Not in gamescope: nothing to bridge.
        execvp(argv[at], argv + at);
        std::perror(argv[at]);
        return 127;
    }
    g_upstream = upstream;

    const std::string name = "gamescope-bridge-" + std::to_string(getpid());
    const std::string path = std::string(dir) + "/" + name;
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (path.size() >= sizeof addr.sun_path) return 1;
    std::strcpy(addr.sun_path, path.c_str());
    unlink(path.c_str());
    const int listener = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (listener < 0 || bind(listener, reinterpret_cast<sockaddr*>(&addr), sizeof addr) < 0 || listen(listener, 16) < 0) {
        logf("can't listen on %s: %s", path.c_str(), std::strerror(errno));
        return 1;
    }

    sigset_t set, old;
    sigemptyset(&set);
    for (int s : {SIGCHLD, SIGTERM, SIGINT, SIGHUP}) sigaddset(&set, s);
    sigprocmask(SIG_BLOCK, &set, &old);
    const int signals = signalfd(-1, &set, SFD_CLOEXEC | SFD_NONBLOCK);

    const pid_t child = fork();
    if (child == 0) {
        sigprocmask(SIG_SETMASK, &old, nullptr);
        setenv("WAYLAND_DISPLAY", name.c_str(), 1);
        setenv("XDG_SESSION_TYPE", "wayland", 1);
        execvp(argv[at], argv + at);
        std::perror(argv[at]);
        _exit(127);
    }

    std::vector<std::unique_ptr<Connection>> connections;
    int status = 0;
    for (bool running = true; running;) {
        std::vector<pollfd> fds{{listener, POLLIN, 0}, {signals, POLLIN, 0}};
        for (const auto& c : connections) {
            fds.push_back({c->cin.fd, static_cast<short>(POLLIN | (c->cout.pending() ? POLLOUT : 0)), 0});
            fds.push_back({c->sin.fd, static_cast<short>(POLLIN | (c->sout.pending() ? POLLOUT : 0)), 0});
        }
        const size_t x = fds.size();
        const bool xUp = g_x && !xcb_connection_has_error(g_x);
        if (xUp) fds.push_back({xcb_get_file_descriptor(g_x), POLLIN, 0});
        uint64_t wake = UINT64_MAX;
        for (const auto& c : connections) wake = std::min(wake, c->nextTimer());
        timespec wait{};
        if (wake != UINT64_MAX) {
            const uint64_t now = nowNs(), left = wake > now ? wake - now : 0;
            wait = {static_cast<time_t>(left / 1000000000ull), static_cast<long>(left % 1000000000ull)};
        }
        if (ppoll(fds.data(), fds.size(), wake == UINT64_MAX ? nullptr : &wait, nullptr) < 0) {
            if (errno != EINTR) break;
            for (pollfd& f : fds) f.revents = 0;
        }
        if (xUp && fds[x].revents) while (xcb_generic_event_t* e = xcb_poll_for_event(g_x)) std::free(e);
        if (fds[1].revents) {
            signalfd_siginfo si;
            while (read(signals, &si, sizeof si) == sizeof si) {
                if (si.ssi_signo != SIGCHLD) kill(child, static_cast<int>(si.ssi_signo));
            }
            int st;
            for (pid_t p; (p = waitpid(-1, &st, WNOHANG)) > 0;) {
                if (p != child) continue;
                status = WIFEXITED(st) ? WEXITSTATUS(st) : 128 + WTERMSIG(st);
                running = false;
            }
        }
        std::vector<bool> dead(connections.size());
        for (size_t n = 0; n < connections.size(); n++) {
            Connection& c = *connections[n];
            bool ok = true;
            // Gamescope first: a protocol error of its reaches the app before the connection goes.
            if (fds[3 + n * 2].revents & (POLLIN | POLLHUP | POLLERR)) ok = c.fromServer();
            if (ok) ok = c.backlog();
            if (ok && fds[2 + n * 2].revents & (POLLIN | POLLHUP | POLLERR)) ok = c.fromClient();
            if (ok) c.timers();
            dead[n] = !c.flush() || !ok;
        }
        for (size_t n = connections.size(); n-- > 0;) if (dead[n]) connections.erase(connections.begin() + static_cast<long>(n));
        if (fds[0].revents) {
            for (int fd; (fd = accept4(listener, nullptr, nullptr, SOCK_CLOEXEC)) >= 0;) {
                const int up = connectUpstream();
                if (up < 0) close(fd);
                else {
                    connections.push_back(std::make_unique<Connection>(fd, up));
                    connections.back()->flush();
                }
            }
        }
    }
    unlink(path.c_str());
    if (g_x) xcb_disconnect(g_x);
    return status;
}
