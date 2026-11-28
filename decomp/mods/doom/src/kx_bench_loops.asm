; kx_bench_loops.asm: position-independent timing loops for kx_bench.c.  The block _kxb_code.._kxb_code_end is copied
; into SDRAM / internal SRAM and called there, so every function in it uses only relative branches and registers.
;   kxb_nops(n)                 32 instructions per iteration (29 NOP + ADD + BNE:D + NOP): instruction fetch rate
;   kxb_read(p, words, passes)  3 instructions per word (LD, ADDN, ADDN), words a multiple of 8; returns the sum
;   kxb_write(p, words, passes) 2 instructions per word (ST, ADDN), words a multiple of 8

	.program	"kx_bench_loops"
	.section	CODE_4, CODE, align=4

	.global	_kxb_code
	.global	_kxb_nops
	.global	_kxb_read
	.global	_kxb_write
	.global	_kxb_code_end
	.align	4
_kxb_code:
_kxb_nops:
NP_LOOP:
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	NOP
	ADD	#-1,R4
	BNE:D	NP_LOOP
	NOP
	RET

	.align	4
_kxb_read:
	LDI:8	#0,R0
RD_PASS:
	MOV	R4,R1
	MOV	R5,R2
RD_LOOP:
	LD	@R1,R3
	ADDN	#4,R1
	ADDN	R3,R0
	LD	@R1,R3
	ADDN	#4,R1
	ADDN	R3,R0
	LD	@R1,R3
	ADDN	#4,R1
	ADDN	R3,R0
	LD	@R1,R3
	ADDN	#4,R1
	ADDN	R3,R0
	LD	@R1,R3
	ADDN	#4,R1
	ADDN	R3,R0
	LD	@R1,R3
	ADDN	#4,R1
	ADDN	R3,R0
	LD	@R1,R3
	ADDN	#4,R1
	ADDN	R3,R0
	LD	@R1,R3
	ADDN	#4,R1
	ADDN	R3,R0
	ADD	#-8,R2
	BNE	RD_LOOP
	ADD	#-1,R6
	BNE	RD_PASS
	MOV	R0,R4
	RET

	.align	4
_kxb_write:
	LDI:8	#0,R0
WR_PASS:
	MOV	R4,R1
	MOV	R5,R2
WR_LOOP:
	ST	R0,@R1
	ADDN	#4,R1
	ST	R0,@R1
	ADDN	#4,R1
	ST	R0,@R1
	ADDN	#4,R1
	ST	R0,@R1
	ADDN	#4,R1
	ST	R0,@R1
	ADDN	#4,R1
	ST	R0,@R1
	ADDN	#4,R1
	ST	R0,@R1
	ADDN	#4,R1
	ST	R0,@R1
	ADDN	#4,R1
	ADD	#-8,R2
	BNE	WR_LOOP
	ADD	#-1,R6
	BNE	WR_PASS
	RET

	.align	4
_kxb_code_end:
	.end
