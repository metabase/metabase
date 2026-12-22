// Native codec for the trusted-fixture transport experiment.
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <future>
#include <iostream>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string_view>
#include <thread>
#include <utility>
#include <vector>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>

namespace {
constexpr uint32_t literal = UINT32_MAX;
constexpr unsigned workers = 4;
constexpr unsigned batch_entries = 2048;
constexpr size_t batch_bytes = 3 << 20;
constexpr std::string_view magic = "CEE1";
using Bytes = std::vector<char>;

void require(bool ok, const char* message) {
    if (!ok) throw std::runtime_error(message);
}

void read_bytes(char* data, size_t size) {
    require(size == 0 || bool(std::cin.read(data, size)), "Truncated transport input");
}

void write_bytes(const char* data, size_t size) {
    require(size == 0 || bool(std::cout.write(data, size)), "Cannot write transport stream");
}

void end_input() {
    require(std::cin.peek() == EOF && std::cin.eof(), "Unexpected transport input");
}

uint32_t read_uint() {
    char data[4];
    read_bytes(data, sizeof data);
    uint32_t value = 0;
    for (unsigned i = 0; i < 4; ++i) value |= uint32_t(uint8_t(data[i])) << (8 * i);
    return value;
}

void append_uint(Bytes& out, uint32_t value) {
    for (unsigned i = 0; i < 4; ++i) out.push_back(char(uint8_t(value >> (8 * i))));
}

class Mapping {
    char* data_;
    size_t size_;
public:
    Mapping(int fd, size_t size, int protection, int flags) : size_(size) {
        void* mapping = mmap(nullptr, size, protection, flags, fd, 0);
        require(mapping != MAP_FAILED, "Cannot map JAR");
        data_ = static_cast<char*>(mapping);
    }
    ~Mapping() { munmap(data_, size_); }
    char* data() const { return data_; }
};

template<class Result> class Pool {
    std::mutex mutex_;
    std::condition_variable ready_;
    std::deque<std::packaged_task<Result()>> queue_;
    bool stopping_ = false;
    std::vector<std::thread> threads_;
public:
    void start() {
        for (unsigned i = 0; i < workers; ++i) {
            threads_.emplace_back([this] {
                for (;;) {
                    std::packaged_task<Result()> job;
                    {
                        std::unique_lock<std::mutex> lock(mutex_);
                        ready_.wait(lock, [this] { return stopping_ || !queue_.empty(); });
                        if (queue_.empty()) return;
                        job = std::move(queue_.front());
                        queue_.pop_front();
                    }
                    job();
                }
            });
        }
    }
    ~Pool() {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            stopping_ = true;
        }
        ready_.notify_all();
        for (auto& thread : threads_) thread.join();
    }
    template<class Job> std::future<Result> submit(Job job) {
        std::packaged_task<Result()> task(std::move(job));
        auto result = task.get_future();
        {
            std::lock_guard<std::mutex> lock(mutex_);
            queue_.push_back(std::move(task));
        }
        ready_.notify_one();
        return result;
    }
};

class Codec {
    z_stream inflate_{};
    z_stream deflate_{};
public:
    Bytes plain;
    Bytes compressed;

    Codec() {
        require(inflateInit2(&inflate_, -15) == Z_OK, "Cannot initialize inflate");
        if (deflateInit2(&deflate_, 6, Z_DEFLATED, -15, 8, Z_DEFAULT_STRATEGY) != Z_OK) {
            inflateEnd(&inflate_);
            throw std::runtime_error("Cannot initialize deflate");
        }
    }
    ~Codec() {
        inflateEnd(&inflate_);
        deflateEnd(&deflate_);
    }
    void inflate_payload(const char* data, uint32_t size, uint32_t expected) {
        require(inflateReset(&inflate_) == Z_OK, "Cannot reset inflate");
        plain.resize(size_t(expected) + 1);
        inflate_.next_in = reinterpret_cast<Bytef*>(const_cast<char*>(data));
        inflate_.avail_in = size;
        inflate_.next_out = reinterpret_cast<Bytef*>(plain.data());
        inflate_.avail_out = plain.size();
        require(inflate(&inflate_, Z_FINISH) == Z_STREAM_END && inflate_.avail_in == 0 &&
                    inflate_.total_out == expected, "Invalid ZIP DEFLATE payload");
    }
    bool deflate_payload(const char* data, uint32_t size, uint32_t expected) {
        require(deflateReset(&deflate_) == Z_OK, "Cannot reset deflate");
        compressed.resize(size_t(expected) + 1);
        deflate_.next_in = reinterpret_cast<Bytef*>(const_cast<char*>(data));
        deflate_.avail_in = size;
        deflate_.next_out = reinterpret_cast<Bytef*>(compressed.data());
        deflate_.avail_out = compressed.size();
        return deflate(&deflate_, Z_FINISH) == Z_STREAM_END && deflate_.total_out == expected;
    }
};

struct Span { uint32_t offset, size; };

// After the size and count: ordered physical spans, their implicit gaps, then grouped payloads.
// Each payload uses a span index and either the inflated length or a literal marker.
std::vector<Span> read_spans(uint32_t size, uint32_t count, Bytes* wire = nullptr) {
    require(size > 0 && count <= size / 30, "Invalid transport size or span count");
    std::vector<Span> spans;
    uint32_t end = 0;
    for (uint32_t i = 0; i < count; ++i) {
        Span span{read_uint(), read_uint()};
        require(span.offset >= end && span.offset <= size && span.size > 0 && span.size <= size - span.offset,
                "Invalid payload span");
        end = span.offset + span.size;
        spans.push_back(span);
        if (wire) {
            append_uint(*wire, span.offset);
            append_uint(*wire, span.size);
        }
    }
    return spans;
}

template<class Copy> void copy_gaps(const std::vector<Span>& spans, uint32_t size, Copy copy) {
    uint32_t end = 0;
    for (auto span : spans) {
        copy(end, span.offset - end);
        end = span.offset + span.size;
    }
    copy(end, size - end);
}

uint32_t read_index(std::vector<bool>& seen) {
    uint32_t index = read_uint();
    require(index < seen.size() && !seen[index], "Invalid or repeated payload index");
    seen[index] = true;
    return index;
}

struct Payload { uint32_t index, plain; };

void pack(const char* path) {
    std::unique_ptr<FILE, decltype(&fclose)> file(fopen(path, "rb"), fclose);
    require(bool(file), "Cannot open stock JAR");
    int fd = fileno(file.get());
    struct stat info{};
    uint32_t size = read_uint(), count = read_uint();
    require(fstat(fd, &info) == 0 && info.st_size == size, "Stock JAR size changed");
    Bytes header(magic.begin(), magic.end());
    append_uint(header, size);
    append_uint(header, count);
    const auto spans = read_spans(size, count, &header);
    const Mapping source(fd, size, PROT_READ, MAP_PRIVATE);
    write_bytes(header.data(), header.size());
    copy_gaps(spans, size, [&](auto offset, auto length) { write_bytes(source.data() + offset, length); });

    std::vector<bool> seen(count);
    Pool<Bytes> pool;
    pool.start();
    std::deque<std::future<Bytes>> pending;
    auto write_batch = [&] {
        auto data = pending.front().get();
        pending.pop_front();
        write_bytes(data.data(), data.size());
    };
    for (uint32_t i = 0; i < count;) {
        std::vector<Payload> batch;
        size_t bytes = 0;
        do {
            uint32_t index = read_index(seen), plain = read_uint();
            batch.push_back({index, plain});
            bytes += plain == literal ? spans[index].size : plain;
            ++i;
        } while (i < count && batch.size() < batch_entries && bytes < batch_bytes);

        pending.push_back(pool.submit([batch = std::move(batch), bytes, &spans, &source] {
            thread_local Codec codec;
            Bytes data;
            data.reserve(bytes + 8 * batch.size());
            for (auto [index, plain] : batch) {
                auto [offset, size] = spans[index];
                const char* original = source.data() + offset;
                if (plain != literal) {
                    codec.inflate_payload(original, size, plain);
                    if (!codec.deflate_payload(codec.plain.data(), plain, size) ||
                        memcmp(original, codec.compressed.data(), size) != 0) plain = literal;
                }
                append_uint(data, index);
                append_uint(data, plain);
                const char* body = plain == literal ? original : codec.plain.data();
                data.insert(data.end(), body, body + (plain == literal ? size : plain));
            }
            return data;
        }));
        if (pending.size() == 2 * workers) write_batch();
    }
    end_input();
    while (!pending.empty()) write_batch();
    require(bool(std::cout.flush()), "Cannot flush transport stream");
}

struct Body { Span span; uint32_t plain; size_t offset; };

void restore() {
    char marker[magic.size()];
    read_bytes(marker, sizeof marker);
    require(std::string_view(marker, sizeof marker) == magic, "Invalid transport header");
    uint32_t size = read_uint(), count = read_uint();
    const auto spans = read_spans(size, count);
    require(ftruncate(STDOUT_FILENO, size) == 0, "Cannot size restored JAR");
    const Mapping output(STDOUT_FILENO, size, PROT_READ | PROT_WRITE, MAP_SHARED);
    copy_gaps(spans, size, [&](auto offset, auto length) { read_bytes(output.data() + offset, length); });

    std::vector<bool> seen(count);
    Pool<void> pool;
    pool.start();
    std::deque<std::future<void>> pending;
    auto wait_for_batch = [&] {
        pending.front().get();
        pending.pop_front();
    };
    for (uint32_t i = 0; i < count;) {
        std::vector<Body> batch;
        Bytes data;
        do {
            auto span = spans[read_index(seen)];
            uint32_t plain = read_uint();
            size_t length = plain == literal ? span.size : plain;
            size_t offset = data.size();
            batch.push_back({span, plain, offset});
            if (length) {
                data.resize(offset + length);
                read_bytes(data.data() + offset, length);
            }
            ++i;
        } while (i < count && batch.size() < batch_entries && data.size() < batch_bytes);

        pending.push_back(pool.submit([batch = std::move(batch), data = std::move(data), &output] {
            thread_local Codec codec;
            for (auto [span, plain, offset] : batch) {
                const char* body = plain == 0 ? "" : data.data() + offset;
                if (plain != literal) {
                    require(codec.deflate_payload(body, plain, span.size), "Re-DEFLATE length differs from stock JAR");
                    body = codec.compressed.data();
                }
                memcpy(output.data() + span.offset, body, span.size);
            }
        }));
        if (pending.size() == 2 * workers) wait_for_batch();
    }
    end_input();
    while (!pending.empty()) wait_for_batch();
    require(fsync(STDOUT_FILENO) == 0, "Cannot sync restored JAR");
}
} // namespace

int main(int argc, char** argv) {
    std::ios::sync_with_stdio(false);
    std::cin.tie(nullptr);
    try {
        std::string_view mode = argc > 1 ? argv[1] : "";
        if (argc == 3 && mode == "pack") pack(argv[2]);
        else if (argc == 2 && mode == "restore") restore();
        else if (argc == 2 && mode == "version") std::cout << "zlib " << zlibVersion() << '\n';
        else throw std::runtime_error("Expected pack STOCK, restore, or version");
    } catch (const std::exception& error) {
        std::cerr << "Compact EE transport: " << error.what() << '\n';
        return 1;
    }
}
