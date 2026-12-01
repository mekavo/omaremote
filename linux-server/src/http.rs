use std::io::{self, Read};

const MAX_HEADERS: usize = 16 * 1024;
const MAX_BODY: usize = 64 * 1024;

pub struct Request {
    pub method: String,
    pub path: String,
    pub authorization: Option<String>,
    pub session: Option<String>,
    pub protocol: Option<String>,
    pub keep_alive: bool,
    pub body: String,
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

// Explicit opt-in control persistence. Do not rely on packet boundaries or accept
// ambiguous framing. Limits apply before allocating the declared body.
pub fn read_request(reader: &mut impl Read) -> io::Result<Request> {
    let mut headers = Vec::new();
    while !headers.ends_with(b"\r\n\r\n") {
        if headers.len() >= MAX_HEADERS {
            return Err(invalid("request headers too large"));
        }
        let mut byte = [0];
        reader.read_exact(&mut byte)?;
        headers.push(byte[0]);
    }
    let headers = std::str::from_utf8(&headers).map_err(|_| invalid("invalid header encoding"))?;
    let mut lines = headers.split("\r\n");
    let parts: Vec<_> = lines
        .next()
        .unwrap_or_default()
        .split_whitespace()
        .collect();
    if parts.len() != 3
        || !matches!(parts[0], "GET" | "POST")
        || !parts[1].starts_with('/')
        || parts[2] != "HTTP/1.1"
    {
        return Err(invalid("invalid request line"));
    }
    let mut length = None;
    let mut authorization = None;
    let mut session = None;
    let mut protocol = None;
    let mut connection = None;
    for line in lines.take_while(|line| !line.is_empty()) {
        let (name, value) = line
            .split_once(':')
            .ok_or_else(|| invalid("invalid header"))?;
        let value = value.trim();
        match name.to_ascii_lowercase().as_str() {
            "connection" => {
                if connection.is_some() {
                    return Err(invalid("duplicate connection header"));
                }
                connection = Some(value.to_owned());
            }
            "content-length" => {
                if length.is_some()
                    || value.is_empty()
                    || !value.bytes().all(|b| b.is_ascii_digit())
                {
                    return Err(invalid("ambiguous content length"));
                }
                let parsed = value
                    .parse::<usize>()
                    .map_err(|_| invalid("invalid content length"))?;
                let limit = if parts[1] == "/media/signal" {
                    128 * 1024
                } else if parts[0] == "POST" && parts[1] == "/clipboard" {
                    // A 64 KiB UTF-8 clipboard may expand to six times its
                    // length when represented as a JSON string.
                    MAX_BODY * 6 + 64
                } else {
                    MAX_BODY
                };
                if parsed > limit {
                    return Err(invalid("request body too large"));
                }
                length = Some(parsed);
            }
            "transfer-encoding" => return Err(invalid("transfer encoding unsupported")),
            "authorization" => {
                if authorization.is_some() {
                    return Err(invalid("duplicate authorization"));
                }
                authorization = Some(value.to_owned());
            }
            "x-omaremote-session" => {
                if session.is_some()
                    || value.len() != 48
                    || !value
                        .bytes()
                        .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
                {
                    return Err(invalid("invalid or duplicate session ID"));
                }
                session = Some(value.to_owned());
            }
            "x-omaremote-protocol" => {
                if protocol.is_some() {
                    return Err(invalid("duplicate protocol version"));
                }
                protocol = Some(value.to_owned());
            }
            _ => {}
        }
    }
    if parts[0] == "POST" && length.is_none() {
        return Err(invalid("content length required"));
    }
    let mut body = vec![0; length.unwrap_or(0)];
    reader.read_exact(&mut body)?;
    Ok(Request {
        method: parts[0].to_owned(),
        path: parts[1].to_owned(),
        authorization,
        session,
        protocol,
        keep_alive: connection
            .as_deref()
            .is_some_and(|v| v.eq_ignore_ascii_case("keep-alive")),
        body: String::from_utf8(body).map_err(|_| invalid("invalid body encoding"))?,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    struct Fragmented<'a>(&'a [u8]);
    impl Read for Fragmented<'_> {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            let count = self.0.len().min(buf.len()).min(2);
            buf[..count].copy_from_slice(&self.0[..count]);
            self.0 = &self.0[count..];
            Ok(count)
        }
    }
    #[test]
    fn fragmented_headers_and_body_are_complete() {
        let mut input = Fragmented(b"POST /input HTTP/1.1\r\naUtHoRiZaTiOn: Bearer example\r\nContent-Length: 16\r\n\r\n{\"text\":\"hello\"}");
        let request = read_request(&mut input).unwrap();
        assert_eq!(request.path, "/input");
        assert_eq!(request.authorization.as_deref(), Some("Bearer example"));
        assert_eq!(request.body, "{\"text\":\"hello\"}");
    }
    #[test]
    fn rejects_ambiguous_or_oversized_framing() {
        for input in [
            "POST /input HTTP/1.1\r\nContent-Length: 1\r\nContent-Length: 1\r\n\r\nx",
            "POST /input HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n",
            "POST /input HTTP/1.1\r\nContent-Length: 65537\r\n\r\n",
            "POST /input HTTP/1.1\r\n\r\n",
            "GET /health HTTP/1.1\r\nAuthorization: a\r\nAuthorization: b\r\n\r\n",
            "GET /health HTTP/1.1\r\nX-Omaremote-Session: bad\r\n\r\n",
            "GET /health HTTP/1.1\r\nX-Omaremote-Protocol: 2\r\nX-Omaremote-Protocol: 2\r\n\r\n",
        ] {
            assert!(read_request(&mut input.as_bytes()).is_err());
        }
    }
    #[test]
    fn rejects_truncated_body() {
        assert!(
            read_request(&mut &b"POST /input HTTP/1.1\r\nContent-Length: 8\r\n\r\nx"[..]).is_err()
        );
    }
    #[test]
    fn clipboard_json_expansion_is_bounded_and_route_specific() {
        let payload = "\\u0001".repeat(65536);
        let body = format!("{{\"text\":\"{payload}\"}}");
        let clipboard = format!(
            "POST /clipboard HTTP/1.1\r\nContent-Length: {}\r\n\r\n{body}",
            body.len()
        );
        assert_eq!(
            read_request(&mut clipboard.as_bytes()).unwrap().body.len(),
            body.len()
        );
        for path in ["/input", "/clipboard/", "/health"] {
            let input = format!(
                "POST {path} HTTP/1.1\r\nContent-Length: {}\r\n\r\n",
                body.len()
            );
            assert!(read_request(&mut input.as_bytes()).is_err());
        }
        let too_large = format!(
            "POST /clipboard HTTP/1.1\r\nContent-Length: {}\r\n\r\n",
            MAX_BODY * 6 + 65
        );
        assert!(read_request(&mut too_large.as_bytes()).is_err());
    }
    #[test]
    fn session_identity_is_preserved_and_duplicates_are_rejected() {
        let id = "a".repeat(48);
        let valid = format!(
            "GET /health HTTP/1.1\r\nX-Omaremote-Session: {id}\r\nX-Omaremote-Protocol: 2\r\n\r\n"
        );
        let request = read_request(&mut valid.as_bytes()).unwrap();
        assert_eq!(request.session.as_deref(), Some(id.as_str()));
        assert_eq!(request.protocol.as_deref(), Some("2"));
        let duplicate = format!("GET /health HTTP/1.1\r\nX-Omaremote-Session: {id}\r\nX-Omaremote-Session: {id}\r\n\r\n");
        assert!(read_request(&mut duplicate.as_bytes()).is_err());
    }
}
