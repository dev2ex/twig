use std::{
    fs::File,
    io::{self, Read},
    path::Path,
    sync::Arc,
};

pub(super) const FILE_NAME: &str = "twig-excludes";

#[derive(Default)]
pub(super) struct Rules {
    patterns: Vec<Vec<char>>,
    local_patterns: Vec<Vec<char>>,
    context: String,
    descendants: Option<Arc<Self>>,
}

impl Rules {
    pub fn context(&self) -> &str {
        &self.context
    }

    pub fn matches(&self, name: &str) -> bool {
        if self.patterns.is_empty() && self.local_patterns.is_empty() {
            return false;
        }
        let name: Vec<char> = name.chars().collect();
        self.patterns
            .iter()
            .chain(&self.local_patterns)
            .any(|pattern| wildcard(pattern, &name))
    }

    pub fn read(parent: &Arc<Self>, directory: &File, path: &Path) -> io::Result<Arc<Self>> {
        // Anchored rules apply only to their defining directory's immediate children.
        let parent = parent.descendants.as_ref().unwrap_or(parent);
        let mut file = match open(directory, path) {
            Ok(file) => file,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Arc::clone(parent)),
            Err(error) => return Err(error),
        };
        if !file.metadata()?.is_file() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Expected a regular exclusion file",
            ));
        }
        let mut text = String::new();
        file.read_to_string(&mut text)?;
        let mut additions = Vec::new();
        for (line, value) in text.trim_start_matches('\u{feff}').lines().enumerate() {
            let value = value.trim();
            if value.is_empty() || value.starts_with('#') {
                continue;
            }
            let value = value.strip_suffix('/').unwrap_or(value);
            let (anchored, value) = match value.strip_prefix('/') {
                Some(value) => (true, value),
                None => (false, value),
            };
            if value.is_empty() || value.contains('/') || value.contains('\0') {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!(
                        "Line {}: expected a directory name pattern without a path",
                        line + 1
                    ),
                ));
            }
            additions.push((anchored, value));
        }
        if additions.is_empty() {
            return Ok(Arc::clone(parent));
        }
        let mut rules = Self {
            patterns: parent.patterns.clone(),
            context: parent.context.clone(),
            ..Self::default()
        };
        for (_, value) in additions.iter().filter(|(anchored, _)| !anchored) {
            if rules.context.is_empty() {
                rules.context.push_str("|excludes-v1:");
            }
            // Length-prefixed text is exact and stable, with no hash collision or schema change.
            rules.context.push_str(&format!("{}:{value}", value.len()));
            rules.patterns.push(value.chars().collect());
        }
        let inherited = if rules.patterns.len() == parent.patterns.len() {
            Arc::clone(parent)
        } else {
            Arc::new(rules)
        };
        let local_patterns: Vec<Vec<char>> = additions
            .iter()
            .filter(|(anchored, _)| *anchored)
            .map(|(_, value)| value.chars().collect())
            .collect();
        if local_patterns.is_empty() {
            return Ok(inherited);
        }
        let mut context = inherited.context.clone();
        context.push_str("|local-excludes-v1:");
        for (_, value) in additions.iter().filter(|(anchored, _)| *anchored) {
            context.push_str(&format!("{}:{value}", value.len()));
        }
        Ok(Arc::new(Self {
            patterns: inherited.patterns.clone(),
            local_patterns,
            context,
            descendants: Some(inherited),
        }))
    }
}

fn wildcard(pattern: &[char], name: &[char]) -> bool {
    let (mut p, mut n, mut star) = (0, 0, None);
    while n < name.len() {
        if p < pattern.len() && pattern[p] == '*' {
            star = Some((p, n));
            p += 1;
        } else if p < pattern.len() && (pattern[p] == '?' || pattern[p] == name[n]) {
            p += 1;
            n += 1;
        } else if let Some((at, matched)) = star {
            let next = matched + 1;
            star = Some((at, next));
            p = at + 1;
            n = next;
        } else {
            return false;
        }
    }
    while p < pattern.len() && pattern[p] == '*' {
        p += 1;
    }
    p == pattern.len()
}

fn open(directory: &File, path: &Path) -> io::Result<File> {
    #[cfg(unix)]
    {
        use std::os::fd::{AsRawFd, FromRawFd};
        let _ = path;
        // SAFETY: the directory remains open and the literal is NUL-terminated.
        let fd = unsafe {
            libc::openat(
                directory.as_raw_fd(),
                c"twig-excludes".as_ptr(),
                libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW | libc::O_NONBLOCK,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: this File takes sole ownership of the newly opened descriptor.
        Ok(unsafe { File::from_raw_fd(fd) })
    }
    #[cfg(not(unix))]
    {
        let _ = directory;
        let path = path.join(FILE_NAME);
        if std::fs::symlink_metadata(&path)?.is_symlink() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Exclusion files must not be symbolic links",
            ));
        }
        File::open(path)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wildcard_matches_complete_case_sensitive_unicode_names() {
        for (pattern, name, expected) in [
            ("log", "log", true),
            ("log", "logs", false),
            ("log*", "log", true),
            ("log*", "logs", true),
            ("*log*", "mylogs", true),
            ("*log*", "LOG", false),
            ("*", "anything", true),
            ("日志?", "日志一", true),
            ("日志?", "日志一二", false),
            ("*a?b*", "xxa中byy", true),
            ("*ab", "abab", true),
            ("*ab", "aba", false),
            ("a**b", "axxb", true),
            ("a?", "a", false),
        ] {
            assert_eq!(
                wildcard(
                    &pattern.chars().collect::<Vec<_>>(),
                    &name.chars().collect::<Vec<_>>()
                ),
                expected,
                "{pattern} against {name}"
            );
        }
    }
}
