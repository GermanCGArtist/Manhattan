use anyhow::{ensure, Result};
use flate2::{read::ZlibDecoder, write::ZlibEncoder, Compression};
use std::io::{Read, Write};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

const MAX: usize = 8 * 1024 * 1024;

pub fn var(mut n: usize) -> Vec<u8> {
    let mut v = vec![];
    while n >= 128 {
        v.push(n as u8 | 128);
        n >>= 7;
    }
    v.push(n as u8);
    v
}

pub fn var_i32(n: i32) -> Vec<u8> {
    var(n as u32 as usize)
}

pub fn string(s: &str) -> Vec<u8> {
    [var(s.len()), s.as_bytes().to_vec()].concat()
}

pub fn num(b: &mut &[u8]) -> Result<usize> {
    let mut n = 0;
    for i in 0..5 {
        let (&x, tail) = b
            .split_first()
            .ok_or_else(|| anyhow::anyhow!("short VarInt"))?;
        *b = tail;
        ensure!(i < 4 || x <= 15, "invalid VarInt");
        n |= ((x & 127) as usize) << (7 * i);
        if x < 128 {
            return Ok(n);
        }
    }
    anyhow::bail!("invalid VarInt")
}

pub fn read_varlong_u64(b: &mut &[u8]) -> Result<u64> {
    let mut n = 0u64;
    for i in 0..10 {
        let (&x, tail) = b
            .split_first()
            .ok_or_else(|| anyhow::anyhow!("short VarLong"))?;
        *b = tail;
        ensure!(i < 9 || x <= 1, "invalid VarLong");
        n |= u64::from(x & 127) << (7 * i);
        if x < 128 {
            return Ok(n);
        }
    }
    anyhow::bail!("invalid VarLong")
}

pub fn text<'a>(b: &mut &'a [u8]) -> Result<&'a str> {
    let len = num(b)?;
    ensure!(len <= b.len(), "short string");
    let (s, rest) = b.split_at(len);
    *b = rest;
    Ok(std::str::from_utf8(s)?)
}

pub fn read_u8(b: &mut &[u8]) -> Result<u8> {
    let (&x, tail) = b
        .split_first()
        .ok_or_else(|| anyhow::anyhow!("short u8"))?;
    *b = tail;
    Ok(x)
}

pub fn read_i16(b: &mut &[u8]) -> Result<i16> {
    ensure!(b.len() >= 2, "short i16");
    let (head, tail) = b.split_at(2);
    *b = tail;
    Ok(i16::from_be_bytes(head.try_into()?))
}

pub fn read_i32(b: &mut &[u8]) -> Result<i32> {
    ensure!(b.len() >= 4, "short i32");
    let (head, tail) = b.split_at(4);
    *b = tail;
    Ok(i32::from_be_bytes(head.try_into()?))
}

pub fn read_u64(b: &mut &[u8]) -> Result<u64> {
    ensure!(b.len() >= 8, "short u64");
    let (head, tail) = b.split_at(8);
    *b = tail;
    Ok(u64::from_be_bytes(head.try_into()?))
}

pub fn read_f32(b: &mut &[u8]) -> Result<f32> {
    ensure!(b.len() >= 4, "short f32");
    let (head, tail) = b.split_at(4);
    *b = tail;
    Ok(f32::from_be_bytes(head.try_into()?))
}

pub fn read_f64(b: &mut &[u8]) -> Result<f64> {
    ensure!(b.len() >= 8, "short f64");
    let (head, tail) = b.split_at(8);
    *b = tail;
    Ok(f64::from_be_bytes(head.try_into()?))
}

pub fn read_varint_i32(b: &mut &[u8]) -> Result<i32> {
    Ok(num(b)? as u32 as i32)
}

pub fn read_bytes<'a>(b: &mut &'a [u8], len: usize) -> Result<&'a [u8]> {
    ensure!(b.len() >= len, "short byte slice (need {len}, have {})", b.len());
    let (head, tail) = b.split_at(len);
    *b = tail;
    Ok(head)
}

pub fn pack_block_pos(x: i32, y: i32, z: i32) -> i64 {
    ((i64::from(x) & 0x3FF_FFFF) << 38)
        | ((i64::from(z) & 0x3FF_FFFF) << 12)
        | (i64::from(y) & 0xFFF)
}

pub fn unpack_block_pos(raw: i64) -> (i32, i32, i32) {
    let x = (raw >> 38) as i32;
    let z = ((raw << 26) >> 38) as i32;
    let y = ((raw << 52) >> 52) as i32;
    (x, y, z)
}

pub fn unpack_section_pos(raw: i64) -> (i32, i32, i32) {
    let sx = (raw >> 42) as i32;
    let sz = ((raw << 22) >> 42) as i32;
    let sy = ((raw << 44) >> 44) as i32;
    (sx, sy, sz)
}

pub fn unpack_chunk_pos(raw: u64) -> (i32, i32) {
    (raw as i32, (raw >> 32) as i32)
}

pub fn encode_packet(id: usize, data: &[u8], compression: Option<usize>) -> Result<Vec<u8>> {
    let mut body = var(id);
    body.extend(data);
    if let Some(t) = compression {
        if body.len() >= t {
            let mut z = ZlibEncoder::new(var(body.len()), Compression::fast());
            z.write_all(&body)?;
            body = z.finish()?;
        } else {
            body.insert(0, 0);
        }
    }
    let mut frame = var(body.len());
    frame.extend(body);
    Ok(frame)
}

pub async fn read_packet<R: AsyncRead + Unpin>(
    rx: &mut R,
    compression: Option<usize>,
) -> Result<Vec<u8>> {
    let mut prefix = vec![];
    loop {
        ensure!(prefix.len() < 3, "oversized frame");
        let x = rx.read_u8().await?;
        prefix.push(x);
        if x < 128 {
            break;
        }
    }
    let len = num(&mut prefix.as_slice())?;
    ensure!(len > 0, "empty packet");
    let mut bytes = vec![0; len];
    rx.read_exact(&mut bytes).await?;
    if compression.is_none() {
        return Ok(bytes);
    }
    let mut b = bytes.as_slice();
    let size = num(&mut b)?;
    if size == 0 {
        return Ok(b.to_vec());
    }
    ensure!(size <= MAX, "oversized compressed packet");
    let mut out = Vec::new();
    ZlibDecoder::new(b)
        .take(size as u64 + 1)
        .read_to_end(&mut out)?;
    ensure!(out.len() == size, "invalid compressed size");
    Ok(out)
}

pub struct Wire {
    pub socket: TcpStream,
    pub compression: Option<usize>,
}

impl Wire {
    pub fn new(socket: TcpStream) -> Self {
        Self { socket, compression: None }
    }

    pub async fn send(&mut self, id: usize, data: &[u8]) -> Result<()> {
        let frame = encode_packet(id, data, self.compression)?;
        self.socket.write_all(&frame).await?;
        Ok(())
    }

    pub async fn recv(&mut self) -> Result<Vec<u8>> {
        read_packet(&mut self.socket, self.compression).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn numbers() {
        for x in [0, 127, 128, 777, 65535, u32::MAX as usize] {
            assert_eq!(num(&mut var(x).as_slice()).unwrap(), x)
        }
        assert!(num(&mut &[128u8; 5][..]).is_err());
        assert!(text(&mut &[3, 1][..]).is_err());
    }

    #[test]
    fn packed_positions_signed() {
        for (x, y, z) in [(0, 0, 0), (55, -60, 47), (-30_000_000, -2048, -123456), (1234, 319, -9876)] {
            let p = pack_block_pos(x, y, z);
            assert_eq!(unpack_block_pos(p), (x, y, z));
        }
        let sp = ((i64::from(-2) & 0x3F_FFFF) << 42)
            | ((i64::from(5) & 0x3F_FFFF) << 20)
            | (i64::from(-4) & 0xF_FFFF);
        assert_eq!(unpack_section_pos(sp), (-2, -4, 5));
        let cp = (u64::from((-3i32) as u32)) | (u64::from(7u32) << 32);
        assert_eq!(unpack_chunk_pos(cp), (-3, 7));

        let val = (1234u64 << 12) | 0xABC;
        let mut buf = Vec::new();
        let mut v = val;
        while v >= 128 {
            buf.push((v as u8) | 128);
            v >>= 7;
        }
        buf.push(v as u8);
        assert_eq!(read_varlong_u64(&mut buf.as_slice()).unwrap(), val);
    }

    #[tokio::test]
    async fn compression() -> Result<()> {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
        let mut a = Wire {
            socket: TcpStream::connect(listener.local_addr()?).await?,
            compression: Some(16),
        };
        let mut b = Wire {
            socket: listener.accept().await?.0,
            compression: Some(16),
        };
        for len in [2, 15, 4096] {
            a.send(42, &vec![1; len]).await?;
            assert_eq!(b.recv().await?, [vec![42], vec![1; len]].concat());
        }
        Ok(())
    }
}
