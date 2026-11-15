# M1: storage design

All database and temporary-file I/O belongs to `db.Storage`. All binary numbers
are little endian. Pages are 4096 bytes. A disk is identified by its file object
and page ID together, preventing R:1 and S:1 from colliding in the buffer pool.
Allocation extends a page-aligned file and returns the next ID; only
`Disk.readPage` and `writePage` increment I/O counters. File extension is not
counted as a page write; the new dirty page's eventual write is counted.

## Records and slotted pages

INT is a signed 32-bit integer. VARCHAR has a uint16 UTF-8 byte length followed
by the bytes, checked against its declared maximum (1–255). No null bitmap,
record header, or alignment padding is added. UTF-8 byte length, not Java
character count, controls capacity.

| Byte offset | Bytes | Meaning |
|---|---:|---|
| 0 | 4 | page_id |
| 4 | 2 | slot_count, including deleted slots |
| 6 | 2 | free_end, initially 4096 |
| 8 + 4i | 2 | slot i's record offset, 0 when dead |
| 10 + 4i | 2 | slot i's record length |
| free_end … 4095 | variable | record bytes, growing backward |

Insert needs L+4 contiguous bytes and always appends a slot. Delete zeros that
slot's four bytes and never renumbers/reuses it. There is no compaction. Thus
delete does not change contiguous free space or a directory entry's free-byte
value. `free_end - 8 - 4*slot_count` is the only insertable space.

The direct storage test reproduces free_end values 4096,4083,4063,4050,4050
and free bytes 4088,4071,4047,4030,4030 for the handout's three inserts/delete.
The actual example record `(42,'bob',7)` encodes as:

```text
2a 00 00 00  03 00 62 6f 62  07 00 00 00
```

A real first data page loaded with that record repeatedly has page_id=1,
slot_count=240, free_end=976, and free bytes=8. Slot 0=(4083,13), slot 1=(4070,13),
and slot 239=(976,13). The slot directory ends at byte 967, free space occupies 968–975, and data begins at byte 976.
A 241st tuple allocates a second data page.

The physical maximum record is 4084 bytes once its four-byte slot is included.
The handout's looser 4088-byte record bound is discussed in SPEC_NOTES.md.
Records beyond the physical bound fail before allocating a data page. CSV
errors name the table, input line, and offending column; successful rows before
the error remain loaded and catalog counts are persisted.

## Heap directories

Page 0 is a directory, with the exact required header: uint32 page_id at 0,
uint32 next at 4 (-1 terminates), uint16 entry_count at 8. Entries at 10+6i
contain uint32 data page ID and uint16 free bytes. Capacity is 681 entries.
Directories grow as a linked list. Insert walks them first-fit and updates the
matching entry after insertion. Catalog `num_pages` counts data pages only.
Directory pages are real disk I/O and are included in scan counters.

Scans keep directory ID, entry index, data page ID and slot index as cursor
state. They fetch/decode/unpin one page before returning a tuple, preserving
heap order and pinning no page across `next()`. They never collect table rows.
The API can work with one frame; the specified two-page pin ceiling is a strict
upper bound, and the tests observe a peak of one pin. RID reads/deletes reject
directory pages and dead/out-of-range slots.

## Catalog format

`catalog.db` contains UTF-8 JSON split into 4088-byte payloads, in page order.
Every page has uint32 page_id at offset 0, uint16 payload length at 4, two zero
reserved bytes at 6, then payload at 8. Last payload length determines the end;
there is no external file header. The JSON root is an ordered array of tables:

```json
[{"name":"R","schema":[["a","INT"],["b","VARCHAR",20]],
  "file":"R.db","first_page":0,"num_pages":1,"num_tuples":2,
  "statistics":null}]
```

Statistics later occupy `statistics` in the same table object. Catalog loads,
rewrites and flushes use the pool. Catalog/schema/plan metadata is separate
from tuple working memory. The catalog is not a transactional structure:
rewrites are not crash atomic. Transactions, logging, concurrent writers and
recovery are outside this project's specified scope.

The exact table name `catalog` is reserved because table filenames follow the
required `<table>.db` convention. Storage creation and SQL compile/check reject
that name before allocating pages or changing the catalog. Other identifiers,
including case-distinct names, keep their existing behavior.
Creation also checks filesystem identity before opening or allocating the
candidate table file. A filename that resolves to an existing table or to
catalog.db is rejected, covering case-insensitive filesystems and hard-link or
symlink aliases. Distinct filenames remain allowed when the filesystem can
represent them separately. A nonempty unregistered file is not reused as a
new heap. These failures leave the existing data and catalog entries intact.

## Replacement and ownership

Frames contain bytes, file/page key, pin count, dirty/reference bits, access
timestamp and dirty-write owner. LRU updates timestamps on every fetch.
CLOCK advances past a newly loaded frame, sets its reference bit, and clears
reference bits while sweeping unpinned frames. Both skip pinned frames.
Unpin at zero is an error. A fetch/new page fails before allocation/eviction
if no suitable unpinned frame exists. Invalid page requests are rejected before
changing the replacement state. Dirty eviction and final flush write once,
clear dirty, and attribute the call to the writer's operator.

Retained executor tuple data reserves space from the same pool; cached frames
are evicted as that reservation grows. Budget peaks count resident pages plus
ceil(reserved tuple bytes/4096). Ordinary metadata and the JVM itself are not
claimed to fit in B pages. See M2 for the charged tuple representation.

## Sources and design consequences

1. Ramakrishnan and Gehrke, *Database Management Systems*, 3rd ed., ch. 9:
   separate slot identity from physical record position; never recycle slots.
2. Petrov, *Database Internals* (2019), storage structures and buffer management:
   keep cache identity tied to the file as well as the page and distinguish
   dirty state from pin ownership.
3. O'Neil et al., “The LRU-K Page Replacement Algorithm for Database Disk
   Buffering,” SIGMOD 1993: sequential flooding motivates measuring cyclic
   scans rather than recommending LRU from a hot-set benchmark alone.

The assignment's byte layouts and CLOCK rules take precedence over alternative
layouts/policies described in these references.
