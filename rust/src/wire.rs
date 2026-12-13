use anyhow::{ensure, Result};
use flate2::{read::ZlibDecoder, write::ZlibEncoder, Compression};
use std::io::{Read, Write};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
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
pub fn text<'a>(b: &mut &'a [u8]) -> Result<&'a str> {
    let len = num(b)?;
    ensure!(len <= b.len(), "short string");
    let (s, rest) = b.split_at(len);
    *b = rest;
    Ok(std::str::from_utf8(s)?)
}
pub struct Wire {
    pub socket: TcpStream,
    pub compression: Option<usize>,
}
impl Wire {
    pub async fn send(&mut self, id: usize, data: &[u8]) -> Result<()> {
        let mut body = var(id);
        body.extend(data);
        if let Some(t) = self.compression {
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
        self.socket.write_all(&frame).await?;
        Ok(())
    }
    pub async fn recv(&mut self) -> Result<Vec<u8>> {
        let mut prefix = vec![];
        loop {
            ensure!(prefix.len() < 3, "oversized frame");
            let x = self.socket.read_u8().await?;
            prefix.push(x);
            if x < 128 {
                break;
            }
        }
        let len = num(&mut prefix.as_slice())?;
        ensure!(len > 0, "empty packet");
        let mut bytes = vec![0; len];
        self.socket.read_exact(&mut bytes).await?;
        if self.compression.is_none() {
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
