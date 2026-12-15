use super::{
    browse_page, human_size as size, local_directory, number, prepare_search, selected_position,
    BrowseRow, Result, SearchKind, Sort, UTC_TIMESTAMP_FORMAT,
};
use crossterm::{
    cursor::{Hide, MoveTo, Show},
    event::{self, Event, KeyCode, KeyEventKind, KeyModifiers},
    execute, queue,
    style::{Attribute, Print, SetAttribute},
    terminal::{self, Clear, ClearType, EnterAlternateScreen, LeaveAlternateScreen},
};
use rusqlite::{Connection, OptionalExtension};
use std::{
    io::{self, Write},
    path::{Path, PathBuf},
};
use unicode_width::UnicodeWidthChar;

struct Screen<W: Write>(W);

impl<W: Write> Screen<W> {
    fn open(out: W) -> io::Result<Self> {
        terminal::enable_raw_mode()?;
        let mut screen = Self(out);
        execute!(screen.0, EnterAlternateScreen, Hide)?;
        Ok(screen)
    }
}

impl<W: Write> Drop for Screen<W> {
    fn drop(&mut self) {
        let _ = execute!(
            self.0,
            SetAttribute(Attribute::Reset),
            Show,
            LeaveAlternateScreen
        );
        let _ = terminal::disable_raw_mode();
    }
}

#[derive(Default)]
struct Position {
    selected: i64,
    offset: i64,
}

struct SearchInput {
    kind: SearchKind,
    text: String,
}

impl SearchInput {
    fn new(kind: SearchKind) -> Self {
        Self {
            kind,
            text: String::new(),
        }
    }
}

struct Browser {
    path: String,
    position: Position,
    search: Option<(SearchInput, Position)>,
    search_origin: Option<(String, Position, Sort)>,
    prompt: Option<SearchInput>,
    sort: Sort,
    usage: bool,
    details: bool,
    message: Option<String>,
}

impl Browser {
    fn enter(&mut self, db: &Connection, row: &BrowseRow) -> Result<()> {
        if self.search.is_some() {
            self.leave_search();
            self.search_origin = Some((
                std::mem::replace(&mut self.path, row.directory.clone()),
                std::mem::take(&mut self.position),
                self.sort,
            ));
            self.position = Position {
                selected: if row.is_directory {
                    0
                } else {
                    selected_position(
                        db,
                        &row.directory,
                        row.label.rsplit('/').next().unwrap_or_default(),
                        false,
                        self.sort,
                    )?
                },
                offset: 0,
            };
        } else if row.is_directory {
            self.path.clone_from(&row.directory);
            self.position = Position::default();
        } else {
            self.details = !self.details;
        }
        Ok(())
    }

    fn leave_search(&mut self) {
        if let Some((_, position)) = self.search.take() {
            self.position = position;
        }
    }

    fn back(&mut self, db: &Connection) -> Result<()> {
        if self.search.is_some() {
            self.leave_search();
        } else if let Some(parent) = parent(&self.path) {
            let name = self.path.rsplit('/').next().unwrap_or_default();
            self.position = Position {
                selected: selected_position(db, parent, name, true, self.sort)?,
                offset: 0,
            };
            self.path = parent.to_owned();
        }
        Ok(())
    }

    fn search_input(&self) -> Option<&SearchInput> {
        self.search.as_ref().map(|(input, _)| input)
    }
}

fn parent(path: &str) -> Option<&str> {
    (path != "/").then(|| &path[..path.rfind('/').unwrap_or(0).max(1)])
}

pub(super) fn run(
    db: &Connection,
    path: &str,
    local_root: Option<&Path>,
    out: impl Write,
) -> Result<Option<PathBuf>> {
    let mut screen = Screen::open(out)?;
    let usage = local_root.is_none();
    let mut browser = Browser {
        path: path.to_owned(),
        position: Position::default(),
        search: None,
        search_origin: None,
        prompt: None,
        sort: if usage { Sort::Size } else { Sort::Name },
        usage,
        details: false,
        message: None,
    };
    let mut page_key = None;
    let mut rows = Vec::new();
    loop {
        let (width, height) = terminal::size()?;
        let page = i64::from(height.saturating_sub(4).max(1));
        let position = &mut browser.position;
        position.offset = position.offset.min(position.selected);
        if position.selected >= position.offset + page {
            position.offset = position.selected - page + 1;
        }
        let key = (
            browser.path.clone(),
            browser
                .search_input()
                .map(|input| (input.kind, input.text.clone())),
            browser.position.offset,
            page,
            browser.sort,
        );
        if page_key.as_ref() != Some(&key) {
            rows = browse_page(db, &key.0, key.1.is_some(), key.2, key.3 + 1, key.4)?;
            page_key = Some(key);
        }
        let selected = (browser.position.selected - browser.position.offset) as usize;
        draw(db, &mut screen.0, &browser, &rows, selected, width, height)?;

        let Event::Key(key) = event::read()? else {
            continue;
        };
        if key.kind == KeyEventKind::Release {
            continue;
        }
        if key.code == KeyCode::Char('c') && key.modifiers.contains(KeyModifiers::CONTROL) {
            return Ok(None);
        }
        if let Some(prompt) = &mut browser.prompt {
            match key.code {
                KeyCode::Esc => browser.prompt = None,
                KeyCode::Enter => {
                    let input = browser.prompt.take().expect("search prompt is active");
                    browser.leave_search();
                    if !input.text.is_empty() {
                        prepare_search(db, &input.text, input.kind, browser.sort)?;
                        page_key = None;
                        browser.search = Some((input, std::mem::take(&mut browser.position)));
                    }
                }
                KeyCode::Backspace => {
                    prompt.text.pop();
                }
                KeyCode::Char(c) if !c.is_control() => prompt.text.push(c),
                _ => {}
            }
            continue;
        }
        browser.message = None;
        match key.code {
            KeyCode::Char('c') if local_root.is_some() => {
                let root = local_root.expect("browse has a local root");
                let directory = rows
                    .get(selected)
                    .map(|row| row.directory.as_str())
                    .unwrap_or(&browser.path);
                match local_directory(root, directory) {
                    Ok(destination) => return Ok(Some(destination)),
                    Err(error) => browser.message = Some(error.to_string()),
                }
            }
            KeyCode::Char('q') => return Ok(None),
            KeyCode::Esc => {
                if browser.search.is_some() {
                    browser.leave_search();
                } else if let Some((path, position, sort)) = browser.search_origin.take() {
                    browser.path = path;
                    browser.position = position;
                    browser.sort = sort;
                } else if browser.details {
                    browser.details = false;
                } else {
                    return Ok(None);
                }
            }
            KeyCode::Left | KeyCode::Char('h') if browser.search.is_some() => {
                if let Some(row) = rows.get(selected) {
                    browser.enter(db, row)?;
                } else {
                    browser.leave_search();
                }
            }
            KeyCode::Left | KeyCode::Backspace | KeyCode::Char('h') => browser.back(db)?,
            KeyCode::Right | KeyCode::Enter | KeyCode::Char('l') => {
                if let Some(row) = rows.get(selected) {
                    browser.enter(db, row)?;
                }
            }
            KeyCode::Up | KeyCode::Char('k') => {
                browser.position.selected = browser.position.selected.saturating_sub(1).max(0);
            }
            KeyCode::Down | KeyCode::Char('j') if selected + 1 < rows.len() => {
                browser.position.selected += 1;
            }
            KeyCode::PageUp => {
                browser.position.selected = (browser.position.selected - page).max(0);
                browser.position.offset = (browser.position.offset - page).max(0);
            }
            KeyCode::PageDown if selected + 1 < rows.len() => {
                browser.position.selected += (rows.len() - selected - 1) as i64;
                browser.position.offset +=
                    page.min(browser.position.selected - browser.position.offset);
            }
            KeyCode::Home | KeyCode::Char('g') => browser.position = Position::default(),
            KeyCode::Char('s') => {
                browser.sort = browser.sort.next();
                if let Some(input) = browser.search_input() {
                    prepare_search(db, &input.text, input.kind, browser.sort)?;
                }
                browser.position = Position::default();
                if let Some((_, position)) = &mut browser.search {
                    *position = Position::default();
                }
            }
            KeyCode::Char('i') => browser.details = !browser.details,
            KeyCode::Char('/') => browser.prompt = Some(SearchInput::new(SearchKind::File)),
            KeyCode::Char('D') => browser.prompt = Some(SearchInput::new(SearchKind::Directory)),
            _ => {}
        }
    }
}

fn draw(
    db: &Connection,
    out: &mut impl Write,
    browser: &Browser,
    rows: &[BrowseRow],
    selected: usize,
    width: u16,
    height: u16,
) -> Result<()> {
    queue!(out, Clear(ClearType::All))?;
    if width < 20 || height < 6 {
        cell(out, 0, 0, width.saturating_sub(1), "Resize terminal", false)?;
        out.flush()?;
        return Ok(());
    }
    let columns = width - 1;
    let body = height - 4;
    let mode = if browser.usage {
        "Disk usage"
    } else {
        "Browse"
    };
    let location = match browser.search_input() {
        Some(input) => format!("{}: {}", input.kind.label(), input.text),
        None => browser.path.clone(),
    };
    let order = browser.sort.label();
    cell(
        out,
        0,
        0,
        columns,
        &format!("{mode}  •  {location}  •  {order}"),
        true,
    )?;

    let row = rows.get(selected);
    if browser.usage {
        let total = total_bytes(db, &browser.path)?;
        cell(
            out,
            0,
            1,
            columns,
            "       Size     Share   Space        Name",
            false,
        )?;
        for (index, item) in rows.iter().take(body.into()).enumerate() {
            let percentage = match (item.bytes, total) {
                (Some(bytes), Some(total)) if total > 0 && browser.search.is_none() => {
                    Some(100.0 * (bytes.max(0) as f64) / total as f64)
                }
                _ => None,
            };
            let share = percentage.map_or_else(|| "     -".to_owned(), |p| format!("{p:5.1}%"));
            let filled = percentage.map_or(0, |p| (p / 10.0).round().clamp(0.0, 10.0) as usize);
            let bar = format!("{}{}", "#".repeat(filled), ".".repeat(10 - filled));
            let content = format!("{:>11}  {share}  {bar}  {}", size(item.bytes), label(item));
            cell(
                out,
                0,
                index as u16 + 2,
                columns,
                &content,
                index == selected,
            )?;
        }
        cell(
            out,
            0,
            height - 2,
            columns,
            &format!(
                "Total: {}  {}",
                size(total),
                selection(row, browser.details)
            ),
            false,
        )?;
    } else if columns >= 65 && browser.search.is_none() {
        let left = columns / 4;
        let middle = columns / 5 * 2;
        let right = columns - left - middle;
        cell(out, 0, 1, left, "Parent", false)?;
        cell(out, left, 1, middle, "Directory", false)?;
        cell(out, left + middle, 1, right, "Preview", false)?;

        if let Some(path) = parent(&browser.path) {
            let listing = browse_page(db, path, false, 0, i64::from(body), Sort::Name)?;
            list(
                out,
                &listing,
                body,
                0,
                left,
                listing
                    .iter()
                    .position(|r| r.directory == browser.path && r.is_directory),
            )?;
            if !listing
                .iter()
                .any(|r| r.directory == browser.path && r.is_directory)
            {
                let name = browser.path.rsplit('/').next().unwrap_or_default();
                cell(out, 0, body + 1, left, &format!("{name}/"), true)?;
            }
        }
        list(out, rows, body, left, middle, Some(selected))?;
        if let Some(row) = row {
            if row.is_directory && !browser.details {
                let preview =
                    browse_page(db, &row.directory, false, 0, i64::from(body), browser.sort)?;
                list(out, &preview, body, left + middle, right, None)?;
                if preview.is_empty() {
                    cell(out, left + middle, 2, right, "(empty)", false)?;
                }
            } else {
                cell(out, left + middle, 2, right, &label(row), false)?;
                cell(
                    out,
                    left + middle,
                    3,
                    right,
                    &format!("Size: {} bytes", number(row.bytes)),
                    false,
                )?;
                if body > 2 {
                    cell(
                        out,
                        left + middle,
                        4,
                        right,
                        &format!("Modified: {}", timestamp(db, row.modified)?),
                        false,
                    )?;
                }
            }
        }
        cell(out, 0, height - 2, columns, &selection(row, false), false)?;
    } else {
        list(out, rows, body, 0, columns, Some(selected))?;
        cell(out, 0, height - 2, columns, &selection(row, true), false)?;
    }
    if rows.is_empty() {
        let x = if !browser.usage && columns >= 65 && browser.search.is_none() {
            columns / 4
        } else {
            0
        };
        cell(out, x, 2, columns - x, "(empty)", false)?;
    }
    if let Some(message) = &browser.message {
        queue!(out, MoveTo(0, height - 2), Clear(ClearType::CurrentLine))?;
        cell(out, 0, height - 2, columns, message, false)?;
    }
    let footer = if let Some(prompt) = &browser.prompt {
        format!("{}: {}  [Enter / Esc]", prompt.kind.label(), prompt.text)
    } else if let Some(input) = browser.search_input() {
        let action = match input.kind {
            SearchKind::File => "Locate file",
            SearchKind::Directory => "Open directory",
        };
        let shell = if browser.usage { "" } else { "c Open shell  " };
        format!("{shell}Left/Enter {action}  Esc Back  / Files  D Dirs  q Quit")
    } else if browser.usage {
        "Arrows/hjkl Navigate  / Files  D Dirs  s Sort  i Details  q Quit".to_owned()
    } else {
        "c Open shell  Arrows/hjkl Navigate  / Files  D Dirs  s Sort  q Quit".to_owned()
    };
    cell(out, 0, height - 1, columns, &footer, true)?;
    out.flush()?;
    Ok(())
}

fn total_bytes(db: &Connection, path: &str) -> rusqlite::Result<Option<i64>> {
    db.query_row(
        "SELECT total_bytes FROM index_directories WHERE path=?1 AND present=1",
        [path],
        |row| row.get(0),
    )
    .optional()
}

fn timestamp(db: &Connection, ms: Option<i64>) -> rusqlite::Result<String> {
    let utc: Option<String> = db.query_row(
        "SELECT strftime(?2, ?1 / 1000.0, 'unixepoch')",
        rusqlite::params![ms, UTC_TIMESTAMP_FORMAT],
        |row| row.get(0),
    )?;
    Ok(utc.map_or_else(|| "-".into(), |stamp| format!("{stamp} UTC")))
}

fn list(
    out: &mut impl Write,
    rows: &[BrowseRow],
    height: u16,
    x: u16,
    width: u16,
    selected: Option<usize>,
) -> io::Result<()> {
    for (index, row) in rows.iter().take(height.into()).enumerate() {
        cell(
            out,
            x,
            index as u16 + 2,
            width,
            &label(row),
            selected == Some(index),
        )?;
    }
    Ok(())
}

fn label(row: &BrowseRow) -> String {
    format!("{}{}", row.label, if row.is_directory { "/" } else { "" })
}

fn selection(row: Option<&BrowseRow>, details: bool) -> String {
    row.map_or_else(String::new, |row| {
        if details {
            format!(
                "{}  •  {} bytes  •  modified (Unix ms): {}",
                label(row),
                number(row.bytes),
                number(row.modified)
            )
        } else {
            format!("{}  •  {}", label(row), size(row.bytes))
        }
    })
}

fn cell(
    out: &mut impl Write,
    x: u16,
    y: u16,
    width: u16,
    text: &str,
    active: bool,
) -> io::Result<()> {
    let safe_text = if text.chars().any(char::is_control) {
        std::borrow::Cow::Owned(text.escape_debug().to_string())
    } else {
        std::borrow::Cow::Borrowed(text)
    };
    let mut used = 0;
    let end = safe_text
        .char_indices()
        .find_map(|(index, c)| {
            used += c.width().unwrap_or(0);
            (used > usize::from(width)).then_some(index)
        })
        .unwrap_or(safe_text.len());
    let clipped = &safe_text[..end];
    queue!(out, MoveTo(x, y))?;
    if active {
        queue!(out, SetAttribute(Attribute::Reverse))?;
    }
    queue!(out, Print(clipped), SetAttribute(Attribute::Reset))
}
