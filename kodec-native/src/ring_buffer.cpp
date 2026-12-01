#include "ring_buffer.h"

#include <cassert>

void InputBuffer::append(const uint8_t* data, size_t size) {
    if (!data || size == 0) return;
    bytes_.insert(bytes_.end(), data, data + size);
    size_ = bytes_.size();
}

void InputBuffer::consume(size_t count) {
    // Over-consume is a caller bug (read position past the end): clamp so
    // the invariant survives a release build, assert in debug builds.
    assert(count <= readable());
    if (count > readable()) count = readable();
    read_pos_ += count;
}

void InputBuffer::window(uint8_t** data, size_t* size) {
    *data = bytes_.empty() ? nullptr : bytes_.data() + read_pos_;
    *size = size_ - read_pos_;
}

void InputBuffer::release(size_t count) {
    // Over-release is a caller bug (dropping unconsumed bytes): clamp so
    // the invariant survives a release build, assert in debug builds.
    assert(count <= consumed());
    if (count > consumed()) count = consumed();
    if (count == 0) return;
    bytes_.erase(bytes_.begin(), bytes_.begin() + static_cast<std::ptrdiff_t>(count));
    read_pos_ -= count;
    size_ = bytes_.size();
}

void InputBuffer::whole(const uint8_t** data, size_t* size) const {
    *data = bytes_.empty() ? nullptr : bytes_.data();
    *size = size_;
}
