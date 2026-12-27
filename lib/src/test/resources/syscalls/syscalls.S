// v0 uses dynamic relocations. v3 encodes CALL_IMM with src=0 and ebpf::hash_symbol_name(name).
.macro invoke name, hash
#ifdef v0
  call \name
#else
  .byte 0x85, 0, 0, 0
  .long \hash
#endif
.endm

// Input: operation, byte, little-endian length, payload. No internal calls.
.globl entrypoint
entrypoint:
  mov64 r6, r2
  ldxb r7, [r6+0]
  ldxb r8, [r6+1]
  // Input bytes remain constrained symbols in the machine. Pass a literal length on each branch.
  ldxh r5, [r6+2]
  mov64 r3, 0
  jeq r5, 0, .Lready
  mov64 r3, 2
  jeq r5, 2, .Lready
  mov64 r3, 3
  jeq r5, 3, .Lready
  mov64 r3, 4
  jeq r5, 4, .Lready
  mov64 r3, 5
  jeq r5, 5, .Lready
  mov64 r3, 6
  jeq r5, 6, .Lready
  mov64 r3, 4097
.Lready:
  add64 r6, 4
  mov64 r1, r6
  mov64 r2, r3
  jeq r7, 0, .Llog
  jeq r7, 1, .Lnumbers
  jeq r7, 2, .Lkey
  jeq r7, 3, .Labort
  jeq r7, 4, .Lpanic
  lddw r9, 0x300000008
  ldxdw r5, [r6+0]
  stxdw [r9+0], r5
  mov64 r1, r9
  mov64 r2, r6
  jne r7, 5, .Lother
  lddw r2, 0x300002000
  stxdw [r2+0], r5
  stb [r2+4096], 33
  ja .Lcopy
.Lother:
  jeq r7, 6, .Loverlap
  jeq r7, 7, .Lright
  jeq r7, 8, .Lleft
  jeq r7, 9, .Lfill
  mov64 r4, r9
  add64 r4, 16
  add64 r2, 8
  jeq r7, 10, .Lcompare
  add64 r4, 1
.Lcompare:
  invoke sol_memcmp_, 0x5fdcde31
  ldxw r8, [r9+16]
  exit
.Loverlap:
  mov64 r2, r9
  add64 r2, 1
.Lcopy:
  invoke sol_memcpy_, 0x717cc4a3
  ja .Lread
.Lright:
  mov64 r2, r9
  add64 r1, 1
  ja .Lmove
.Lleft:
  mov64 r2, r9
  add64 r2, 1
.Lmove:
  invoke sol_memmove_, 0x434371f8
  ja .Lread
.Lfill:
  mov64 r2, r8
  invoke sol_memset_, 0x3770fb22
.Lread:
  ldxdw r6, [r9+0]
  ldxb r7, [r9-1]
  add64 r9, r3
  ldxb r8, [r9-1]
  ldxb r9, [r9+0]
  exit
.Llog:
  // Check a bad pointer separately from the bytewise length bound.
  jne r5, 4097, .LwriteLog
  mov64 r1, -1
  mov64 r2, 1
.LwriteLog:
  invoke sol_log_, 0x207559bd
  exit
.Lnumbers:
  mov64 r1, -1
  mov64 r2, 0
  mov64 r4, 10
  mov64 r5, 255
  invoke sol_log_64_, 0x5c2a3178
  exit
.Lkey:
  invoke sol_log_pubkey, 0x7ef088ca
  exit
.Labort:
  invoke abort, 0xb6fc1a11
  exit
.Lpanic:
  mov64 r3, 42
  mov64 r4, 17
  invoke sol_panic_, 0x686093bb
  exit
