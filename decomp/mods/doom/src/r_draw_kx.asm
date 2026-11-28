; r_draw_kx.asm: R_DrawColumn and R_DrawSpan in FR assembly (replace the C versions in r_draw.c; kx.patch renames
; those to *_C).  Same results as the C (vanilla Doom's &127 column wrap, 64x64 flats), without RANGECHECK.
;
; R_DrawColumn: frac and fracstep are kept shifted left by 9, so the texel index (frac >> 16) & 127 is one LSR #25
; and the wrap comes free with 32-bit overflow.  8 instructions per pixel, 2 pixels per loop (Softune -O4: 14).
; R_DrawSpan: the packed 6.10 / 6.10 position of the C version, mask constant hoisted, 2 pixels per loop:
; 12 per pixel + loop (Softune: 16).
; Registers: R0-R7, R12, R13 only (scratch in the Softune ABI); leaf functions, nothing saved.

	.program	"r_draw_kx"
	.global	_dc_yl
	.global	_dc_yh
	.global	_dc_x
	.global	_dc_iscale
	.global	_dc_texturemid
	.global	_dc_source
	.global	_dc_colormap
	.global	_centery
	.global	_ylookup
	.global	_columnofs
	.global	_ds_x1
	.global	_ds_x2
	.global	_ds_y
	.global	_ds_xfrac
	.global	_ds_yfrac
	.global	_ds_xstep
	.global	_ds_ystep
	.global	_ds_source
	.global	_ds_colormap

	.section	CODE_4, CODE, align=4

	.global	_R_DrawColumn
	.align	4
_R_DrawColumn:
	LDI:32	#_dc_yl,R12
	LD	@R12,R3			; R3 = yl
	LDI:32	#_dc_yh,R12
	LD	@R12,R6
	SUB	R3,R6			; yh - yl
	BN	DC_RET
	ADD	#1,R6			; R6 = count
	LDI:32	#_ylookup,R12
	MOV	R3,R13
	LSL	#2,R13
	LD	@(R13,R12),R1
	LDI:32	#_dc_x,R12
	LD	@R12,R13
	LSL	#2,R13
	LDI:32	#_columnofs,R12
	LD	@(R13,R12),R12
	ADDN	R12,R1			; R1 = dest
	LDI:32	#_dc_iscale,R12
	LD	@R12,R2			; R2 = fracstep
	LDI:32	#_centery,R12
	LD	@R12,R12
	SUBN	R12,R3			; yl - centery
	MUL	R2,R3
	MOV	MDL,R0
	LDI:32	#_dc_texturemid,R12
	LD	@R12,R12
	ADDN	R12,R0			; R0 = frac
	LSL	#9,R0
	LSL	#9,R2
	LDI:32	#_dc_source,R12
	LD	@R12,R4			; R4 = source
	LDI:32	#_dc_colormap,R12
	LD	@R12,R5			; R5 = colormap
	LDI:20	#320,R7
	LDI:8	#1,R12
	AND	R6,R12			; odd count: one pixel first
	BEQ	DC_PAIRS
	MOV	R0,R13
	LSR	#25,R13
	LDUB	@(R13,R4),R12
	MOV	R5,R13
	LDUB	@(R13,R12),R3
	ADDN	R2,R0
	STB	R3,@R1
	ADDN	R7,R1
DC_PAIRS:
	LSR	#1,R6
	BEQ	DC_RET
DC_LOOP:
	MOV	R0,R13
	LSR	#25,R13
	LDUB	@(R13,R4),R12
	MOV	R5,R13
	LDUB	@(R13,R12),R3
	ADDN	R2,R0
	STB	R3,@R1
	ADDN	R7,R1
	MOV	R0,R13
	LSR	#25,R13
	LDUB	@(R13,R4),R12
	MOV	R5,R13
	LDUB	@(R13,R12),R3
	ADDN	R2,R0
	STB	R3,@R1
	ADD	#-1,R6
	BNE:D	DC_LOOP
	ADDN	R7,R1
DC_RET:
	RET

	.global	_R_DrawSpan
	.align	4
_R_DrawSpan:
	LDI:32	#0xFFFF0000,R7
	LDI:32	#_ds_xfrac,R12
	LD	@R12,R1
	LSL	#10,R1
	AND	R7,R1
	LDI:32	#_ds_yfrac,R12
	LD	@R12,R12
	LSR	#6,R12
	EXTUH	R12
	OR	R12,R1			; R1 = position
	LDI:32	#_ds_xstep,R12
	LD	@R12,R4
	LSL	#10,R4
	AND	R7,R4
	LDI:32	#_ds_ystep,R12
	LD	@R12,R12
	LSR	#6,R12
	EXTUH	R12
	OR	R12,R4			; R4 = step
	LDI:32	#_ds_y,R12
	LD	@R12,R13
	LSL	#2,R13
	LDI:32	#_ylookup,R12
	LD	@(R13,R12),R2
	LDI:32	#_ds_x1,R12
	LD	@R12,R0			; R0 = x1
	MOV	R0,R13
	LSL	#2,R13
	LDI:32	#_columnofs,R12
	LD	@(R13,R12),R12
	ADDN	R12,R2			; R2 = dest
	LDI:32	#_ds_x2,R12
	LD	@R12,R3
	SUB	R0,R3			; x2 - x1
	BN	DS_RET
	ADD	#1,R3			; R3 = count
	LDI:32	#_ds_source,R12
	LD	@R12,R5			; R5 = source
	LDI:32	#_ds_colormap,R12
	LD	@R12,R6			; R6 = colormap
	LDI:20	#0xFC0,R7
	LDI:8	#1,R12
	AND	R3,R12
	BEQ	DS_PAIRS
	MOV	R1,R0
	LSR	#4,R0
	AND	R7,R0
	MOV	R1,R13
	LSR	#26,R13
	OR	R0,R13
	LDUB	@(R13,R5),R0
	MOV	R6,R13
	LDUB	@(R13,R0),R0
	ADDN	R4,R1
	STB	R0,@R2
	ADDN	#1,R2
DS_PAIRS:
	LSR	#1,R3
	BEQ	DS_RET
DS_LOOP:
	MOV	R1,R0
	LSR	#4,R0
	AND	R7,R0
	MOV	R1,R13
	LSR	#26,R13
	OR	R0,R13
	LDUB	@(R13,R5),R0
	MOV	R6,R13
	LDUB	@(R13,R0),R0
	ADDN	R4,R1
	STB	R0,@R2
	ADDN	#1,R2
	MOV	R1,R0
	LSR	#4,R0
	AND	R7,R0
	MOV	R1,R13
	LSR	#26,R13
	OR	R0,R13
	LDUB	@(R13,R5),R0
	MOV	R6,R13
	LDUB	@(R13,R0),R0
	ADDN	R4,R1
	STB	R0,@R2
	ADD	#-1,R3
	BNE:D	DS_LOOP
	ADDN	#1,R2
DS_RET:
	RET

	.end
