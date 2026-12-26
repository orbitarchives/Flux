# FLUX MBR boot code - original code written for FLUX (Orbit Archives).
# Relocates to 0x0600, finds active partition, loads its boot sector
# to 0x7C00 via BIOS EDD (INT 13h AH=42h), jumps to it.
    .code16
    .globl _start
_start:
    cli
    xorw %ax, %ax
    movw %ax, %ss
    movw $0x7c00, %sp
    movw %ax, %ds
    movw %ax, %es
    sti
    cld
    movw $0x7c00, %si
    movw $0x0600, %di
    movw $512, %cx
    rep movsb
    ljmp $0, $cont
cont:
    movb %dl, drive
    movw $(0x0600+446), %si
    movw $4, %cx
scan:
    cmpb $0x80, (%si)
    je found
    addw $16, %si
    loop scan
    jmp error
found:
    # DAP at 0x0500
    movw $0x0500, %di
    movb $16, (%di)
    movb $0, 1(%di)
    movw $1, 2(%di)
    movw $0x7c00, 4(%di)
    movw $0, 6(%di)
    movl 8(%si), %eax
    movl %eax, 8(%di)
    movl $0, 12(%di)
    movw %si, %bp          # save partition entry ptr
    movb drive, %dl
    movw $0x0500, %si
    movb $0x42, %ah
    int $0x13
    jc error
    cmpw $0xaa55, 0x7dfe
    jne error
    movb drive, %dl
    movw %bp, %si          # DS:SI -> partition entry (convention)
    ljmp $0, $0x7c00
error:
    movw $msg, %si
1:  lodsb
    testb %al, %al
    jz halt
    movb $0x0e, %ah
    movw $0x0007, %bx
    int $0x10
    jmp 1b
halt:
    cli
    hlt
    jmp halt
msg: .asciz "FLUX: no bootable partition\r\n"
drive: .byte 0x80
