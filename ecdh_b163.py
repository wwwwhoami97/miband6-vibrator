"""ECDH B-163 实现（逐行移植自 Gadgetbridge util/ECDH_B163.java，源自 tiny-ECDH）。

用于 Mi Band 6 新认证协议（2021 chunked auth）的密钥协商。
位向量以 6 个 32 位字（小端）表示，与 Java 实现保持一致的字节布局。
"""

CURVE_DEGREE = 163
ECC_PRV_KEY_SIZE = 24
ECC_PUB_KEY_SIZE = 48

BITVEC_MARGIN = 3
BITVEC_NBITS = CURVE_DEGREE + BITVEC_MARGIN
BITVEC_NWORDS = (BITVEC_NBITS + 31) // 32
BITVEC_NBYTES = 4 * BITVEC_NWORDS

MASK = 0xFFFFFFFF

POLYNOMIAL = [0x000000C9, 0, 0, 0, 0, 0x00000008]
COEFF_B = [0x4A3205FD, 0x512F7874, 0x1481EB10, 0xB8C953CA, 0x0A601907, 0x00000002]
BASE_X = [0xE8343E36, 0xD4994637, 0xA0991168, 0x86A2D57E, 0xF0EBA162, 0x00000003]
BASE_Y = [0x797324F1, 0xB11C5C0C, 0xA2CDD545, 0x71A0094F, 0xD51FBC6C, 0x00000000]
BASE_ORDER = [0xA4234C33, 0x77E70C12, 0x000292FE, 0, 0, 0x00000004]


def _zeros():
    return [0] * BITVEC_NWORDS


def bitvec_get_bit(x, idx):
    return (x[idx // 32] >> (idx & 31)) & 1


def bitvec_clr_bit(x, idx):
    x[idx // 32] &= ~(1 << (idx & 31)) & MASK


def bitvec_copy(x, y):
    x[:] = y


def bitvec_equal(x, y):
    return x == y


def bitvec_set_zero(x):
    for i in range(BITVEC_NWORDS):
        x[i] = 0


def bitvec_is_zero(x):
    return all(v == 0 for v in x)


def bitvec_degree(x):
    i = BITVEC_NWORDS * 32
    y = BITVEC_NWORDS
    while i > 0:
        y -= 1
        if x[y] != 0:
            break
        i -= 32
    if i != 0:
        u32mask = 1 << 31
        while (x[y] & u32mask) == 0:
            u32mask >>= 1
            i -= 1
    return i


def bitvec_lshift(x, y, nbits):
    src = list(y)  # 防止 x 与 y 为同一对象时被覆盖
    nwords = nbits // 32
    for i in range(nwords):
        x[i] = 0
    j = 0
    i = nwords
    while i < BITVEC_NWORDS:
        x[i] = src[j]
        i += 1
        j += 1
    nbits &= 31
    if nbits != 0:
        for i in range(BITVEC_NWORDS - 1, 0, -1):
            x[i] = ((x[i] << nbits) | (x[i - 1] >> (32 - nbits))) & MASK
        x[0] = (x[0] << nbits) & MASK


def gf2field_set_one(x):
    x[0] = 1
    for i in range(1, BITVEC_NWORDS):
        x[i] = 0


def gf2field_is_one(x):
    return x[0] == 1 and all(v == 0 for v in x[1:])


def gf2field_add(z, x, y):
    for i in range(BITVEC_NWORDS):
        z[i] = (x[i] ^ y[i]) & MASK


def gf2field_inc(x):
    x[0] ^= 1


def gf2field_mul(z, x, y):
    tmp = list(x)
    if bitvec_get_bit(y, 0) != 0:
        z[:] = x
    else:
        bitvec_set_zero(z)
    for i in range(1, CURVE_DEGREE):
        bitvec_lshift(tmp, tmp, 1)
        if bitvec_get_bit(tmp, CURVE_DEGREE) != 0:
            gf2field_add(tmp, tmp, POLYNOMIAL)
        if bitvec_get_bit(y, i) != 0:
            gf2field_add(z, z, tmp)


def _gf2field_inv_into(z_out, x):
    u = list(x)
    v = list(POLYNOMIAL)
    g = _zeros()
    z = _zeros()
    gf2field_set_one(z)
    while not gf2field_is_one(u):
        i = bitvec_degree(u) - bitvec_degree(v)
        if i < 0:
            u, v = v, u
            g, z = z, g
            i = -i
        h = _zeros()
        bitvec_lshift(h, v, i)
        gf2field_add(u, u, h)
        h = _zeros()
        bitvec_lshift(h, g, i)
        gf2field_add(z, z, h)
    z_out[:] = z


def gf2point_set_zero(x, y):
    bitvec_set_zero(x)
    bitvec_set_zero(y)


def gf2point_is_zero(x, y):
    return bitvec_is_zero(x) and bitvec_is_zero(y)


def gf2point_double(x, y):
    if bitvec_is_zero(x):
        bitvec_set_zero(y)
    else:
        l = _zeros()
        _gf2field_inv_into(l, x)
        gf2field_mul(l, l, y)
        gf2field_add(l, l, x)
        gf2field_mul(y, x, x)
        gf2field_mul(x, l, l)
        gf2field_inc(l)
        gf2field_add(x, x, l)
        gf2field_mul(l, l, x)
        gf2field_add(y, y, l)


def gf2point_add(x1, y1, x2, y2):
    if not gf2point_is_zero(x2, y2):
        if gf2point_is_zero(x1, y1):
            bitvec_copy(x1, x2)
            bitvec_copy(y1, y2)
        else:
            if bitvec_equal(x1, x2):
                if bitvec_equal(y1, y2):
                    gf2point_double(x1, y1)
                else:
                    gf2point_set_zero(x1, y1)
            else:
                a = _zeros()
                b = _zeros()
                c = _zeros()
                d = _zeros()
                gf2field_add(a, y1, y2)
                gf2field_add(b, x1, x2)
                _gf2field_inv_into(c, b)
                gf2field_mul(c, c, a)
                gf2field_mul(d, c, c)
                gf2field_add(d, d, c)
                gf2field_add(d, d, b)
                gf2field_inc(d)
                gf2field_add(x1, x1, d)
                gf2field_mul(a, x1, c)
                gf2field_add(a, a, d)
                gf2field_add(y1, y1, a)
                bitvec_copy(x1, d)


def gf2point_mul(x, y, exp):
    tmpx = _zeros()
    tmpy = _zeros()
    nbits = bitvec_degree(exp)
    gf2point_set_zero(tmpx, tmpy)
    for i in range(nbits - 1, -1, -1):
        gf2point_double(tmpx, tmpy)
        if bitvec_get_bit(exp, i) != 0:
            gf2point_add(tmpx, tmpy, x, y)
    bitvec_copy(x, tmpx)
    bitvec_copy(y, tmpy)


def gf2point_on_curve(x, y):
    if gf2point_is_zero(x, y):
        return False
    a = _zeros()
    b = _zeros()
    gf2field_mul(a, x, x)
    gf2field_mul(b, a, x)
    gf2field_add(a, a, b)
    gf2field_add(a, a, COEFF_B)
    gf2field_mul(b, y, y)
    gf2field_add(a, a, b)
    gf2field_mul(b, x, y)
    return bitvec_equal(a, b)


def _bytes_to_int(data, offset):
    value = _zeros()
    p = offset
    for i in range(BITVEC_NWORDS):
        value[i] = (
            data[p]
            | (data[p + 1] << 8)
            | (data[p + 2] << 16)
            | (data[p + 3] << 24)
        ) & MASK
        p += 4
    return value


def _ints_to_bytes(ints, offset, out):
    p = offset
    for i in range(BITVEC_NWORDS):
        v = ints[i]
        out[p] = v & 0xFF
        out[p + 1] = (v >> 8) & 0xFF
        out[p + 2] = (v >> 16) & 0xFF
        out[p + 3] = (v >> 24) & 0xFF
        p += 4


def _clear_high_bits(private_key):
    nbits = bitvec_degree(BASE_ORDER)
    for i in range(nbits - 1, BITVEC_NWORDS * 32):
        bitvec_clr_bit(private_key, i)


def ecdh_generate_keys(public_key, private_key):
    priv = _bytes_to_int(private_key, 0)
    pub_x = _zeros()
    pub_y = _zeros()
    bitvec_copy(pub_x, BASE_X)
    bitvec_copy(pub_y, BASE_Y)
    if bitvec_degree(priv) < (CURVE_DEGREE // 2):
        return False
    _clear_high_bits(priv)
    gf2point_mul(pub_x, pub_y, priv)
    _ints_to_bytes(pub_x, 0, public_key)
    _ints_to_bytes(pub_y, BITVEC_NBYTES, public_key)
    return True


def ecdh_shared_secret(private_key, others_pub, output):
    priv = _bytes_to_int(private_key, 0)
    ox = _bytes_to_int(others_pub, 0)
    oy = _bytes_to_int(others_pub, BITVEC_NBYTES)
    if not gf2point_is_zero(ox, oy) and gf2point_on_curve(ox, oy):
        _clear_high_bits(priv)
        out_x = _zeros()
        out_y = _zeros()
        bitvec_copy(out_x, ox)
        bitvec_copy(out_y, oy)
        gf2point_mul(out_x, out_y, priv)
        _ints_to_bytes(out_x, 0, output)
        _ints_to_bytes(out_y, BITVEC_NBYTES, output)
        return True
    return False


def generate_public(private_ec: bytes):
    if len(private_ec) != ECC_PRV_KEY_SIZE:
        raise ValueError("private key must be 24 bytes")
    pub = bytearray(ECC_PUB_KEY_SIZE)
    if ecdh_generate_keys(pub, private_ec):
        return bytes(pub)
    return None


def generate_shared(private_ec: bytes, remote_public_ec: bytes):
    if len(private_ec) != ECC_PRV_KEY_SIZE or len(remote_public_ec) != ECC_PUB_KEY_SIZE:
        raise ValueError("bad key size")
    shared = bytearray(ECC_PUB_KEY_SIZE)
    if ecdh_shared_secret(private_ec, remote_public_ec, shared):
        return bytes(shared)
    return None
