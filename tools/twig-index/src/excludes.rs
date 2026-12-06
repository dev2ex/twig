use std::{
    fs::File,
    io::{self, Read},
    path::Path,
    sync::Arc,
};

pub(super) const FILE_NAME: &str = ".twigignore";

#[derive(Default)]
pub(super) struct Rules {
    parent: Option<Arc<Self>>,
    base: String,
    patterns: Vec<Rule>,
    context: String,
}
struct Rule {
    anchored: bool,
    exclude: bool,
    tokens: Vec<Token>,
}
enum Token {
    Literal(char),
    Any,
    Star,
    Tree,
    Directories,
    Class(bool, Vec<(char, char)>),
}

impl Rules {
    pub fn context(&self) -> &str {
        &self.context
    }
    pub fn matches(&self, key: &str) -> bool {
        self.decision(key).unwrap_or(false)
    }
    fn decision(&self, key: &str) -> Option<bool> {
        let relative = if self.base == "." {
            Some(key)
        } else {
            key.strip_prefix(&format!("{}/", self.base))
        };
        if let Some(relative) = relative {
            for rule in self.patterns.iter().rev() {
                let name = if rule.anchored {
                    relative
                } else {
                    relative.rsplit('/').next().unwrap_or(relative)
                };
                if wildcard(&rule.tokens, name) {
                    return Some(rule.exclude);
                }
            }
        }
        self.parent.as_ref().and_then(|parent| parent.decision(key))
    }
    pub fn read(
        parent: &Arc<Self>,
        directory: &File,
        path: &Path,
        key: &str,
    ) -> io::Result<Arc<Self>> {
        let mut file = match open(directory, path) {
            Ok(file) => file,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Arc::clone(parent)),
            Err(e) => return Err(e),
        };
        if !file.metadata()?.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Expected a regular exclusion file",
            ));
        }
        let mut text = String::new();
        file.by_ref()
            .take(1024 * 1024 + 1)
            .read_to_string(&mut text)?;
        if text.len() > 1024 * 1024 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Rule file exceeds 1 MiB",
            ));
        }
        let patterns = parse(&text)?;
        if patterns.is_empty() {
            return Ok(Arc::clone(parent));
        }
        let context = format!(
            "{}|twigignore-v2:{}:{key}{}:{text}",
            parent.context,
            key.len(),
            text.len()
        );
        Ok(Arc::new(Self {
            parent: Some(Arc::clone(parent)),
            base: key.into(),
            patterns,
            context,
        }))
    }
}
fn parse(text: &str) -> io::Result<Vec<Rule>> {
    let mut rules = Vec::new();
    for (number, raw) in text.trim_start_matches('\u{feff}').lines().enumerate() {
        let mut line = raw.trim_end_matches('\r');
        while line.ends_with(' ') {
            if line[..line.len() - 1]
                .chars()
                .rev()
                .take_while(|c| *c == '\\')
                .count()
                % 2
                == 1
            {
                break;
            }
            line = &line[..line.len() - 1];
        }
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        if line.contains('\0') {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("Line {}: NUL in directory pattern", number + 1),
            ));
        }
        let exclude = !line.starts_with('!');
        if !exclude {
            line = &line[1..];
        }
        line = line.strip_suffix('/').unwrap_or(line);
        if line.is_empty() {
            continue;
        }
        let anchored = line.contains('/');
        line = line.strip_prefix('/').unwrap_or(line);
        let tokens = compile(line).map_err(|e| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                format!("Line {}: {e}", number + 1),
            )
        })?;
        rules.push(Rule {
            anchored,
            exclude,
            tokens,
        });
    }
    Ok(rules)
}
fn compile(pattern: &str) -> Result<Vec<Token>, &'static str> {
    let p: Vec<char> = pattern.chars().collect();
    let mut tokens = Vec::new();
    let mut i = 0;
    while i < p.len() {
        tokens.push(match p[i] {
            '\\' => {
                i += 1;
                Token::Literal(*p.get(i).ok_or("Trailing escape")?)
            }
            '?' => Token::Any,
            '*' => {
                let start = i;
                while i + 1 < p.len() && p[i + 1] == '*' {
                    i += 1;
                }
                let tree = i > start
                    && (start == 0 || p[start - 1] == '/')
                    && (i + 1 == p.len() || p[i + 1] == '/');
                if tree && i + 1 < p.len() {
                    i += 1;
                    Token::Directories
                } else if tree {
                    Token::Tree
                } else {
                    Token::Star
                }
            }
            '[' => {
                let mut end = i + 1;
                if p.get(end) == Some(&'!') || p.get(end) == Some(&'^') {
                    end += 1;
                }
                if p.get(end) == Some(&']') {
                    end += 1;
                }
                while end < p.len() && p[end] != ']' {
                    end += 1;
                }
                if end == p.len() {
                    Token::Literal('[')
                } else {
                    let negate = p[i + 1] == '!';
                    let mut at = i + 1 + usize::from(negate);
                    let mut ranges = Vec::new();
                    while at < end {
                        if at + 2 < end && p[at + 1] == '-' {
                            ranges.push((p[at], p[at + 2]));
                            at += 3;
                        } else {
                            ranges.push((p[at], p[at]));
                            at += 1;
                        }
                    }
                    i = end;
                    Token::Class(negate, ranges)
                }
            }
            c => Token::Literal(c),
        });
        i += 1;
    }
    Ok(tokens)
}
fn wildcard(tokens: &[Token], name: &str) -> bool {
    let name: Vec<char> = name.chars().collect();
    let mut matched = vec![false; name.len() + 1];
    matched[0] = true;
    for token in tokens {
        let mut next = vec![false; name.len() + 1];
        match token {
            Token::Star | Token::Tree => {
                for i in 0..=name.len() {
                    next[i] |= matched[i];
                    if i < name.len() && next[i] && (matches!(token, Token::Tree) || name[i] != '/')
                    {
                        next[i + 1] = true;
                    }
                }
            }
            Token::Directories => {
                let mut reachable = false;
                for i in 0..=name.len() {
                    next[i] |= matched[i];
                    reachable |= matched[i];
                    if i < name.len() && reachable && name[i] == '/' {
                        next[i + 1] = true;
                    }
                }
            }
            _ => {
                for i in 0..name.len() {
                    let accept = match token {
                        Token::Literal(c) => *c == name[i],
                        Token::Any => name[i] != '/',
                        Token::Class(negate, ranges) => {
                            name[i] != '/'
                                && (ranges.iter().any(|(a, b)| *a <= name[i] && name[i] <= *b)
                                    != *negate)
                        }
                        _ => false,
                    };
                    next[i + 1] = matched[i] && accept;
                }
            }
        }
        matched = next;
    }
    matched[name.len()]
}
fn open(directory: &File, path: &Path) -> io::Result<File> {
    #[cfg(unix)]
    {
        use std::os::fd::{AsRawFd, FromRawFd};
        let _ = path;
        // SAFETY: the parent descriptor remains open; the name is a literal C string.
        let fd = unsafe {
            libc::openat(
                directory.as_raw_fd(),
                c".twigignore".as_ptr(),
                libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW | libc::O_NONBLOCK,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: this File takes sole ownership of the new descriptor.
        Ok(unsafe { File::from_raw_fd(fd) })
    }
    #[cfg(not(unix))]
    {
        let _ = directory;
        let path = path.join(FILE_NAME);
        if std::fs::symlink_metadata(&path)?.is_symlink() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Rule files must not be symlinks",
            ));
        }
        File::open(path)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn gitignore_directory_globs_and_escapes() {
        for (pattern, yes, no) in [
            ("log*", "logs", "a/logs"),
            ("cache/**/tmp", "cache/tmp", "a/cache/tmp"),
            ("cache/**/tmp", "cache/a/b/tmp", "cache/atmp"),
            ("**/log?", "a/log1", "a/log12"),
            ("[a-c]og", "bog", "dog"),
            ("[!a-c]og", "dog", "bog"),
            (r"\!keep", "!keep", "keep"),
        ] {
            let p = compile(pattern).unwrap();
            assert!(wildcard(&p, yes), "{pattern} {yes}");
            assert!(!wildcard(&p, no), "{pattern} {no}");
        }
    }
}
