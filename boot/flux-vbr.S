# FLUX FAT32 VBR boot code - original code written for FLUX.
# Loaded at 0x7C00, BPB at standard offsets, code starts at offset 90.
# Finds BOOTMGR in root directory, loads it to 2000:0000 following the
# FAT chain, jumps to it. BIOS EDD reads (INT 13h AH=42h), 1 sector/call.
    .code16
    .globl _start
# variables (absolute, low memory scratch)
    .set DAP,    0x0500
    .set V_DRIVE,0x0520
    .set V_FAT,  0x0524   # FAT start LBA (dword)
    .set V_DATA, 0x0528   # data start LBA
    .set V_SPC,  0x052c   # sectors per cluster (byte)
    .set V_CLUS, 0x0530   # current cluster
    .set V_DEST, 0x0534   # destination segment (word)
    .set V_LBA,  0x0538   # scratch LBA
    .set V_CNT,  0x053c   # scratch count (word)
_start:
    xorw %ax, %ax
    movw %ax, %ss
    movw $0x7c00, %sp
    movw %ax, %ds
    movw %ax, %es
    cld
    movb %dl, V_DRIVE
    # spc
    movb 0x7c0d, %al
    movb %al, V_SPC
    # fatStart = hidden + reserved
    movl 0x7c1c, %eax
    movzwl 0x7c0e, %ebx
    addl %ebx, %eax
    movl %eax, V_FAT
    # dataStart = fatStart + nfats * fatSize32
    movl 0x7c24, %eax
    movzbl 0x7c10, %ebx
    imull %ebx, %eax
    addl V_FAT, %eax
    movl %eax, V_DATA
    # root cluster
    movl 0x7c2c, %eax
    movl %eax, V_CLUS
root_loop:
    # read root cluster to 1000:0000
    movw $0x1000, V_DEST
    call read_cluster
    # scan entries: 512/32 * spc entries at 1000:0000
    movzbl V_SPC, %ecx
    shll $4, %ecx              # entries = spc*16
    xorw %di, %di
    movw $0x1000, %ax
    movw %ax, %es
scan:
    cmpb $0, %es:(%di)
    je error                   # end of directory
    # deleted (E5) and LFN entries cannot match the name compare below
    # compare 11 bytes with "BOOTMGR    "
    pushw %cx
    pushw %di
    movw $name, %si
    movw $11, %cx
    repe cmpsb
    popw %di
    popw %cx
    je found
next:
    addw $32, %di
    loop scan
    # next root cluster
    call next_cluster
    cmpl $0x0ffffff8, %eax
    jae error
    movl %eax, V_CLUS
    jmp root_loop
found:
    movzwl %es:20(%di), %eax
    shll $16, %eax
    movzwl %es:26(%di), %ebx
    orl %ebx, %eax
    movl %eax, V_CLUS
    movw $0x2000, V_DEST
load_loop:
    call read_cluster
    # advance dest segment by spc*32 paragraphs
    movzbl V_SPC, %eax
    shll $5, %eax
    addw %ax, V_DEST
    call next_cluster
    cmpl $0x0ffffff8, %eax
    jae done
    movl %eax, V_CLUS
    jmp load_loop
done:
    movb V_DRIVE, %dl
    ljmp $0x2000, $0
# read_cluster: read V_CLUS to V_DEST:0000
read_cluster:
    movl V_CLUS, %eax
    subl $2, %eax
    movzbl V_SPC, %ebx
    imull %ebx, %eax
    addl V_DATA, %eax
    movl %eax, V_LBA
    movzbl V_SPC, %eax
    movw %ax, V_CNT
    xorw %bx, %bx              # offset within dest segment
rc_loop:
    movl V_LBA, %eax
    movw V_DEST, %cx
    call read_sector           # es:bx = dest (read_sector sets es=cx)
    incl V_LBA
    addw $512, %bx
    decw V_CNT
    jnz rc_loop
    ret
# next_cluster: returns next cluster of V_CLUS in eax
next_cluster:
    movl V_CLUS, %eax
    shll $2, %eax              # byte offset in FAT
    movl %eax, %ebx
    shrl $9, %eax              # FAT sector index
    addl V_FAT, %eax
    andw $511, %bx            # offset in sector
    pushw %bx
    movw $0x1000, %cx
    xorw %bx, %bx
    call read_sector
    popw %bx
    movw $0x1000, %ax
    movw %ax, %es
    movl %es:(%bx), %eax
    andl $0x0fffffff, %eax
    ret
# read_sector: eax=LBA, cx=dest segment, bx=dest offset. Clobbers si,di,dx
read_sector:
    movw $DAP, %di
    movl $0x00010010, (%di)
    movw %bx, 4(%di)
    movw %cx, 6(%di)
    movl %eax, 8(%di)
    xorl %eax, %eax
    movl %eax, 12(%di)
    pushw %bx
    movw $DAP, %si
    movb V_DRIVE, %dl
    movb $0x42, %ah
    int $0x13
    popw %bx
    jc error
    ret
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
    jmp halt
name: .ascii "BOOTMGR    "
msg: .asciz "BOOTMGR?\r\n"
