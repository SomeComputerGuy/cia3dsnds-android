#include "util.h"

#include <tc/io/FileStream.h>
#include <tc/io/SubStream.h>
#include <tc/io/IOUtil.h>

#ifndef _WIN32
#include <cstdint>
#include <fcntl.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef SYNC_FILE_RANGE_WRITE
#define SYNC_FILE_RANGE_WRITE 2
#endif
#ifndef SYNC_FILE_RANGE_WAIT_AFTER
#define SYNC_FILE_RANGE_WAIT_AFTER 4
#endif
#endif

extern "C" int cia3ds_cancelled(void);

namespace ctrtool
{

/* Kick writeback of [offset, offset+length), wait for it, and drop
 * its page-cache pages, so a multi-gigabyte streaming write does not
 * leave gigabytes of dirty pages buffered in cache (Android's lmkd
 * kills other apps under the resulting memory pressure). WRITE alone
 * would only queue the writeback: the pages would still be dirty at
 * the FADV_DONTNEED below and could not be evicted. Best-effort:
 * errors ignored. sync_file_range goes through the syscall because
 * bionic declares it only from API 26. 32-bit ARM has no
 * __NR_sync_file_range -- only __NR_arm_sync_file_range (341), which
 * is sync_file_range2 (fd, flags, offset, length). Off Linux there is
 * no SYS_sync_file_range (and macOS has no posix_fadvise either), so
 * the helper is a no-op stub there and the desktop builds keep
 * working. Local patch, see ../../LOCAL-PATCHES.md. */
void dropCacheBehind(int fd, int64_t offset, int64_t length)
{
#if defined(__linux__) && (defined(SYS_sync_file_range) || (defined(__arm__) && defined(__NR_arm_sync_file_range)))
	if (fd < 0) return;
#if defined(__arm__) && defined(__NR_arm_sync_file_range)
	/* 32-bit halves, not 64-bit values: a 64-bit argument to the
	 * variadic syscall() is padded to an even register and pushed on
	 * the stack (AAPCS), and bionic's syscall() shifts its arguments
	 * down one register, so the kernel would read the padding and
	 * off_lo as the offset. Halves land in registers/stack in the
	 * order sync_file_range2 (fd, flags, offset, length) expects,
	 * like musl's __SYSCALL_LL_O split. */
	::syscall(__NR_arm_sync_file_range, fd, SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER, (uint32_t)offset, (uint32_t)((uint64_t)offset >> 32), (uint32_t)length, (uint32_t)((uint64_t)length >> 32));
#else
	::syscall(SYS_sync_file_range, fd, (off_t)offset, (off_t)length, SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER);
#endif
	::posix_fadvise(fd, (off_t)offset, (off_t)length, POSIX_FADV_DONTNEED);
#else
	(void)fd; (void)offset; (void)length;
#endif
}

}

void ctrtool::writeSubStreamToFile(const std::shared_ptr<tc::io::IStream>& in_stream, int64_t offset, int64_t length, const tc::io::Path& out_path, tc::ByteData& cache)
{
	writeStreamToStream(std::make_shared<tc::io::SubStream>(tc::io::SubStream(in_stream, offset, length)), std::make_shared<tc::io::FileStream>(tc::io::FileStream(out_path, tc::io::FileMode::Create, tc::io::FileAccess::Write)), cache);
}

void ctrtool::writeSubStreamToFile(const std::shared_ptr<tc::io::IStream>& in_stream, int64_t offset, int64_t length, const tc::io::Path& out_path, size_t cache_size)
{
	writeStreamToStream(std::make_shared<tc::io::SubStream>(tc::io::SubStream(in_stream, offset, length)), std::make_shared<tc::io::FileStream>(tc::io::FileStream(out_path, tc::io::FileMode::Create, tc::io::FileAccess::Write)), cache_size);
}

void ctrtool::writeStreamToFile(const std::shared_ptr<tc::io::IStream>& in_stream, const tc::io::Path& out_path, tc::ByteData& cache)
{
	writeStreamToStream(in_stream, std::make_shared<tc::io::FileStream>(tc::io::FileStream(out_path, tc::io::FileMode::Create, tc::io::FileAccess::Write)), cache);
}

void ctrtool::writeStreamToFile(const std::shared_ptr<tc::io::IStream>& in_stream, const tc::io::Path& out_path, size_t cache_size)
{
	writeStreamToStream(in_stream, std::make_shared<tc::io::FileStream>(tc::io::FileStream(out_path, tc::io::FileMode::Create, tc::io::FileAccess::Write)), cache_size);
}

void ctrtool::writeStreamToStream(const std::shared_ptr<tc::io::IStream>& in_stream, const std::shared_ptr<tc::io::IStream>& out_stream, tc::ByteData& cache)
{
	// iterate thru child files
	size_t cache_read_len;
	
	in_stream->seek(0, tc::io::SeekOrigin::Begin);
	out_stream->seek(0, tc::io::SeekOrigin::Begin);
	/* Page-cache hygiene: every 64MiB written, kick writeback and drop
	 * the cache behind the write cursor (see dropCacheBehind). */
	tc::io::FileStream* out_file = dynamic_cast<tc::io::FileStream*>(out_stream.get());
	int out_fd = out_file != nullptr ? out_file->fd() : -1;
	int64_t written_anchor = 0;
	int64_t since_drop = 0;
	for (int64_t remaining_data = in_stream->length(); remaining_data > 0;)
	{
		if (cia3ds_cancelled())
		{
			throw tc::io::IOException("ctrtool::writeStreamToStream()", "Cancelled.");
		}

		cache_read_len = in_stream->read(cache.data(), cache.size());
		if (cache_read_len == 0)
		{
			throw tc::io::IOException("ctrtool::writeStreamToStream()", "Failed to read from source streeam.");
		}

		out_stream->write(cache.data(), cache_read_len);
		since_drop += int64_t(cache_read_len);
		if (since_drop >= 0x4000000)
		{
			dropCacheBehind(out_fd, written_anchor, since_drop);
			written_anchor += since_drop;
			since_drop = 0;
		}

		remaining_data -= int64_t(cache_read_len);
	}
}

void ctrtool::writeStreamToStream(const std::shared_ptr<tc::io::IStream>& in_stream, const std::shared_ptr<tc::io::IStream>& out_stream, size_t cache_size)
{
	tc::ByteData cache = tc::ByteData(cache_size);
	writeStreamToStream(in_stream, out_stream, cache);
}