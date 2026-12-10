use ec0_crypto::{
    respond_hybrid_handshake, AeadSessionChannel, CryptoError, DeviceIdentity,
    HandshakeClientHello, HandshakeServerHello, HybridHandshakeInitiator,
};
use ec0_protocol::{sha256_hex, WireEnvelope};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

pub struct EncryptedLink {
    stream: TcpStream,
    channel: AeadSessionChannel,
    pub peer_device_id: String,
}

impl EncryptedLink {
    pub async fn connect_as_client(
        mut stream: TcpStream,
        identity: &DeviceIdentity,
        pinned_peer_pub: Option<&[u8; 32]>,
    ) -> Result<Self, Box<dyn std::error::Error + Send + Sync>> {
        let (init, cli_hello) = HybridHandshakeInitiator::start(identity)?;
        write_raw_frame(&mut stream, &serde_json::to_vec(&cli_hello)?).await?;
        let srv_raw = read_raw_frame(&mut stream).await?;
        let srv_hello: HandshakeServerHello = serde_json::from_slice(&srv_raw)?;
        let secret = init.finish(&srv_hello, pinned_peer_pub)?;
        Ok(Self {
            stream,
            channel: AeadSessionChannel::new(&secret),
            peer_device_id: srv_hello.device_id,
        })
    }

    pub async fn accept_as_server(
        mut stream: TcpStream,
        identity: &DeviceIdentity,
        pinned_peer_pub: Option<&[u8; 32]>,
    ) -> Result<Self, Box<dyn std::error::Error + Send + Sync>> {
        let cli_raw = read_raw_frame(&mut stream).await?;
        let cli_hello: HandshakeClientHello = serde_json::from_slice(&cli_raw)?;
        let (srv_hello, secret) = respond_hybrid_handshake(identity, &cli_hello, pinned_peer_pub)?;
        write_raw_frame(&mut stream, &serde_json::to_vec(&srv_hello)?).await?;
        Ok(Self {
            stream,
            channel: AeadSessionChannel::new(&secret),
            peer_device_id: cli_hello.device_id,
        })
    }

    pub async fn send_envelope(
        &mut self,
        env: &WireEnvelope,
    ) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
        let pt = serde_json::to_vec(env)?;
        let sealed = self.channel.seal_frame(&pt, b"ec0-ctrl")?;
        write_raw_frame(&mut self.stream, &sealed).await?;
        Ok(())
    }

    pub async fn recv_envelope(
        &mut self,
    ) -> Result<WireEnvelope, Box<dyn std::error::Error + Send + Sync>> {
        let sealed = read_raw_frame(&mut self.stream).await?;
        let pt = self.channel.open_frame(&sealed, b"ec0-ctrl")?;
        Ok(serde_json::from_slice(&pt)?)
    }

    pub async fn send_bulk_bytes(
        &mut self,
        data: &[u8],
    ) -> Result<String, Box<dyn std::error::Error + Send + Sync>> {
        const CHUNK: usize = 256 * 1024;
        for slice in data.chunks(CHUNK) {
            let sealed = self.channel.seal_frame(slice, b"ec0-bulk")?;
            write_raw_frame(&mut self.stream, &sealed).await?;
        }
        let eof = self.channel.seal_frame(&[], b"ec0-bulk")?;
        write_raw_frame(&mut self.stream, &eof).await?;
        Ok(sha256_hex(data))
    }

    pub async fn recv_bulk_bytes(
        &mut self,
    ) -> Result<(Vec<u8>, String), Box<dyn std::error::Error + Send + Sync>> {
        let mut out = Vec::new();
        loop {
            let sealed = read_raw_frame(&mut self.stream).await?;
            let chunk = self.channel.open_frame(&sealed, b"ec0-bulk")?;
            if chunk.is_empty() { break; }
            out.extend_from_slice(&chunk);
        }
        let digest = sha256_hex(&out);
        Ok((out, digest))
    }

    pub fn tx_epoch(&self) -> u32 { self.channel.tx_epoch() }
}

async fn write_raw_frame(stream: &mut TcpStream, body: &[u8]) -> std::io::Result<()> {
    let len = (body.len() as u32).to_be_bytes();
    stream.write_all(&len).await?;
    stream.write_all(body).await?;
    stream.flush().await
}

async fn read_raw_frame(
    stream: &mut TcpStream,
) -> Result<Vec<u8>, Box<dyn std::error::Error + Send + Sync>> {
    let mut len_buf = [0u8; 4];
    stream.read_exact(&mut len_buf).await?;
    let len = u32::from_be_bytes(len_buf) as usize;
    if len > ec0_crypto::MAX_AEAD_FRAME_BYTES + 64 {
        return Err(Box::new(CryptoError::FrameTooLarge(len, ec0_crypto::MAX_AEAD_FRAME_BYTES)));
    }
    let mut buf = vec![0u8; len];
    stream.read_exact(&mut buf).await?;
    Ok(buf)
}
