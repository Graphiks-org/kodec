#include "ring_buffer.h"

void RingBuffer::append(const uint8_t* data, size_t size) {
    if (!data || size == 0) return;
    bytes_.insert(bytes_.end(), data, data + size);
    size_ = bytes_.size();
}

void RingBuffer::consume(size_t count) {
    read_pos_ += count;  // precondition: count <= readable()
}

void RingBuffer::window(uint8_t** data, size_t* size) {
    *data = bytes_.empty() ? nullptr : bytes_.data() + read_pos_;
    *size = size_ - read_pos_;
}

void RingBuffer::release(size_t count) {
    // precondition: count <= consumed(); compacts the retained suffix.
    if (count == 0) return;
    bytes_.erase(bytes_.begin(), bytes_.begin() + static_cast<std::ptrdiff_t>(count));
    read_pos_ -= count;
    size_ = bytes_.size();
}

void RingBuffer::whole(const uint8_t** data, size_t* size) const {
    *data = bytes_.empty() ? nullptr : bytes_.data();
    *size = size_;
}
