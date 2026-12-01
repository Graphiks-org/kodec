#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

/* Contiguous accumulating buffer of a session's input bytes.
 *
 * append() adds to the end; window() exposes the UNREAD bytes as one
 * contiguous span; consume() advances the read position as the consumer
 * (the JPEG header reader) digests bytes; release() drops a consumed
 * prefix and compacts the storage, so what is retained after it is the
 * unconsumed window plus whatever the owner chose to keep. whole()
 * exposes every retained byte, consumed or not: the session's whole-input
 * consumers (kodec::open and the engines, which copy the bytes they need
 * at open) read from it, and the JPEG header verdict re-reads it.
 *
 * Pointers handed out by window()/whole() are invalidated by append()
 * (reallocation) and release() (compaction): consumers must not hold them
 * across calls that grow or compact the buffer. append() may allocate
 * (bad_alloc propagates; session entry points map it to KDC_OUT_OF_MEMORY).
 */
class InputBuffer {
public:
    /* Copies the bytes; grows the buffer as needed. */
    void append(const uint8_t* data, size_t size);
    /* Advance the unread position by count bytes (the consumer digested
       them); count must not exceed readable(). */
    void consume(size_t count);
    /* Contiguous view of the unread bytes; *data may be null when *size
       is 0. */
    void window(uint8_t** data, size_t* size);
    /* Drop count consumed bytes from the front (compacts the storage);
       count must not exceed consumed(). */
    void release(size_t count);
    /* Rewind the read position to the start of the retained input: the
       JPEG header reader discards libjpeg's state wholesale after a
       transient allocation failure and restarts its parse from byte 0. */
    void rewind() { read_pos_ = 0; }
    size_t consumed() const { return read_pos_; }
    size_t readable() const { return size_ - read_pos_; }
    size_t size() const { return size_; }
    /* Contiguous view of every retained byte; *data may be null when
       *size is 0. */
    void whole(const uint8_t** data, size_t* size) const;

private:
    std::vector<uint8_t> bytes_;
    size_t read_pos_ = 0;  // consumed prefix, retained until release()
    size_t size_ = 0;      // bytes appended (== bytes_.size())
};
