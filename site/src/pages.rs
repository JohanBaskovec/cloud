//! The HTML version of the site, for visitors without JavaScript, search
//! engines and link previews. Every page is the terminal itself, run once in
//! a browser with no animation and saved (see prerender/prerender.py), so the
//! text lives in one place: static/text.js. With JavaScript, the terminal
//! replaces the page's HTML version and plays the animation as usual.
//!
//! Addresses: /en/, /en/help, /en/resume, /en/contact, /en/projects,
//! /en/legal, /en/privacy and the French /fr/, /fr/aide, /fr/cv, /fr/contact,
//! /fr/projets, /fr/mentions_legales, /fr/confidentialite. Without a
//! language (/, /cv...), the browser's preferred language is used. The prompt
//! is a form that sends the command to /run.

use std::{collections::HashMap, sync::LazyLock};

use axum::{
    extract::Query,
    http::{HeaderMap, HeaderValue, StatusCode, Uri, header},
    response::{IntoResponse, Redirect, Response},
};
use serde::Deserialize;

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub enum Lang {
    En,
    Fr,
}

impl Lang {
    fn code(self) -> &'static str {
        match self {
            Lang::En => "en",
            Lang::Fr => "fr",
        }
    }

    fn other(self) -> Lang {
        match self {
            Lang::En => Lang::Fr,
            Lang::Fr => Lang::En,
        }
    }

    pub fn parse(code: &str) -> Option<Lang> {
        match code {
            "en" => Some(Lang::En),
            "fr" => Some(Lang::Fr),
            _ => None,
        }
    }

    /// The visitor's preferred language among ours (Accept-Language), else English.
    pub fn negotiate(headers: &HeaderMap) -> Lang {
        let accept = headers.get(header::ACCEPT_LANGUAGE).and_then(|v| v.to_str().ok()).unwrap_or("");
        let mut best = (Lang::En, -1.0_f32);
        for item in accept.split(',') {
            let mut parts = item.trim().split(';');
            let tag = parts.next().unwrap_or("").trim().to_ascii_lowercase();
            let q = parts
                .find_map(|p| p.trim().strip_prefix("q="))
                .and_then(|q| q.parse().ok())
                .unwrap_or(1.0);
            let lang = match tag.split('-').next() {
                Some("fr") => Lang::Fr,
                Some("en") => Lang::En,
                _ => continue,
            };
            if q > best.1 {
                best = (lang, q);
            }
        }
        best.0
    }
}

/// The pages with their own address: (route, English name, French name).
const ROUTES: [(&str, &str, &str); 6] = [
    ("help", "help", "aide"),
    ("resume", "resume", "cv"),
    ("contact", "contact", "contact"),
    ("projects", "projects", "projets"),
    ("legal", "legal", "mentions_legales"),
    ("privacy", "privacy", "confidentialite"),
];

fn route_of(name: &str) -> Option<&'static str> {
    ROUTES.iter().find(|(_, en, fr)| name == *en || name == *fr).map(|(route, _, _)| *route)
}

fn route_name(route: &str, lang: Lang) -> &'static str {
    let (_, en, fr) = ROUTES.iter().find(|(r, _, _)| *r == route).expect("known route");
    if lang == Lang::En { en } else { fr }
}

fn path_of(route: Option<&str>, lang: Lang) -> String {
    format!("/{}/{}", lang.code(), route.map_or("", |r| route_name(r, lang)))
}

/// Saved by prerender.py next to the pages: pieces for /run and the contact form.
#[derive(Deserialize)]
struct Pieces {
    /// The prompt line with the command, "XCMDX" standing for the command.
    echo: String,
    /// "bash: XCMDX: command not found" and the hint below it.
    not_found: String,
    /// What each simple command prints ("whoami", "uname -a"...).
    fragments: HashMap<String, String>,
    /// Contact form errors: "name", "email", "message", "too_many", "failed".
    contact_errors: HashMap<String, String>,
}

struct Site {
    /// "home", "help", "resume", "contact", "contact_sent", "projects", and
    /// "blank" (an empty terminal, for /run).
    pages: HashMap<&'static str, String>,
    pieces: Pieces,
}

macro_rules! site {
    ($lang:literal) => {{
        let page = |html: &str| {
            // The login banner: this server's kernel and distribution.
            let system = &*crate::SYSTEM;
            let field = |key: &str| escape(system[key].as_str().unwrap_or(""));
            html.replace("%KERNEL%", &field("kernel"))
                .replace("%VERSION%", &field("version"))
                .replace("%MACHINE%", &field("machine"))
                .replace("%DISTRO%", &field("distro"))
        };
        let pages = HashMap::from([
            ("home", page(include_str!(concat!("../prerendered/", $lang, "/home.html")))),
            ("help", page(include_str!(concat!("../prerendered/", $lang, "/help.html")))),
            ("resume", page(include_str!(concat!("../prerendered/", $lang, "/resume.html")))),
            ("contact", page(include_str!(concat!("../prerendered/", $lang, "/contact.html")))),
            ("contact_sent", page(include_str!(concat!("../prerendered/", $lang, "/contact_sent.html")))),
            ("projects", page(include_str!(concat!("../prerendered/", $lang, "/projects.html")))),
            ("legal", page(include_str!(concat!("../prerendered/", $lang, "/legal.html")))),
            ("privacy", page(include_str!(concat!("../prerendered/", $lang, "/privacy.html")))),
            ("blank", page(include_str!(concat!("../prerendered/", $lang, "/blank.html")))),
        ]);
        let pieces = include_str!(concat!("../prerendered/", $lang, "/pieces.json"));
        let mut pieces: Pieces = serde_json::from_str(pieces).expect(concat!("prerendered/", $lang, "/pieces.json"));
        for html in pieces.fragments.values_mut() {
            *html = page(html);
        }
        Site { pages, pieces }
    }};
}

static EN: LazyLock<Site> = LazyLock::new(|| site!("en"));
static FR: LazyLock<Site> = LazyLock::new(|| site!("fr"));

fn site(lang: Lang) -> &'static Site {
    match lang {
        Lang::En => &EN,
        Lang::Fr => &FR,
    }
}

pub fn escape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            c => out.push(c),
        }
    }
    out
}

fn html(status: StatusCode, lang: Lang, negotiated: bool, body: String) -> Response {
    let mut response = (status, [(header::CONTENT_TYPE, "text/html; charset=utf-8"), (header::CACHE_CONTROL, "no-cache")], body)
        .into_response();
    let headers = response.headers_mut();
    headers.insert(header::CONTENT_LANGUAGE, HeaderValue::from_static(lang.code()));
    if negotiated {
        headers.insert(header::VARY, HeaderValue::from_static("Accept-Language"));
    }
    response
}

/// A page made of the empty terminal plus lines printed at the end.
fn terminal_with(lang: Lang, lines: &str) -> String {
    site(lang).pages["blank"].replacen("<!--end-->", lines, 1)
}

fn echo(lang: Lang, command: &str) -> String {
    site(lang).pieces.echo.replace("XCMDX", &escape(command))
}

/// GET pages: /, /en/..., /fr/..., /cv... (after the static files).
pub fn page(uri: &Uri, headers: &HeaderMap) -> Response {
    let segments: Vec<&str> = uri.path().split('/').filter(|s| !s.is_empty()).collect();
    let (lang, name, negotiated) = match segments.as_slice() {
        [] => (Lang::negotiate(headers), None, true),
        [code] if Lang::parse(code).is_some() => (Lang::parse(code).unwrap(), None, false),
        [code, name] if Lang::parse(code).is_some() => (Lang::parse(code).unwrap(), Some(*name), false),
        [name] => (Lang::negotiate(headers), Some(*name), true),
        _ => return not_found_page(uri, headers),
    };
    let route = match name {
        None => None,
        Some(name) => match route_of(name) {
            Some(route) => Some(route),
            None => return not_found_page(uri, headers),
        },
    };
    // /fr/help -> /fr/aide: one address per page and language.
    if let (Some(route), Some(name), false) = (route, name, negotiated)
        && name != route_name(route, lang)
    {
        return Redirect::permanent(&path_of(Some(route), lang)).into_response();
    }
    let body = site(lang).pages[route.unwrap_or("home")].replace(EMPTY_FIELDS.0, "").replace(EMPTY_FIELDS.1, "").replace(EMPTY_FIELDS.2, "").replacen(STATUS, "", 1);
    html(StatusCode::OK, lang, negotiated, body)
}

fn not_found_page(uri: &Uri, headers: &HeaderMap) -> Response {
    let lang = Lang::negotiate(headers);
    let path = uri.path();
    let lines = format!("{}{}", echo(lang, &format!("cd {path}")), site(lang).pieces.not_found.replace("XCMDX", &escape(path)));
    html(StatusCode::NOT_FOUND, lang, true, terminal_with(lang, &lines))
}

#[derive(Deserialize)]
pub struct RunQuery {
    #[serde(default)]
    cmd: String,
    lang: Option<String>,
}

/// GET /run?cmd=whoami&lang=en: the prompt, without JavaScript.
pub async fn run(Query(q): Query<RunQuery>, headers: HeaderMap) -> Response {
    let lang = q.lang.as_deref().and_then(Lang::parse).unwrap_or_else(|| Lang::negotiate(&headers));
    let line = q.cmd.split_whitespace().collect::<Vec<_>>().join(" ");
    if line.chars().count() > 200 {
        return Redirect::to(&path_of(None, lang)).into_response();
    }
    let (first, args) = line.split_once(' ').unwrap_or((&line, ""));
    let name = first.to_lowercase();
    let home = |lang: Lang| Redirect::to(&path_of(None, lang)).into_response();
    let go = |route: &str| Redirect::to(&path_of(Some(route), lang)).into_response();

    match name.as_str() {
        "" | "clear" | "effacer" | "cls" | "ssh" | "reconnect" => return home(lang),
        "?" | "h" | "man" => return go("help"),
        "change_language" | "changer_langue" | "language" | "langue" | "lang" => {
            let wanted = match args.to_lowercase().as_str() {
                "en" | "english" | "anglais" => Lang::En,
                "fr" | "french" | "francais" | "français" => Lang::Fr,
                _ => lang.other(),
            };
            return home(wanted);
        }
        "cat" | "less" | "more" if ["resume.txt", "cv.txt"].contains(&args.to_lowercase().as_str()) => return go("resume"),
        "cat" | "less" | "more" if args.eq_ignore_ascii_case("contact.txt") => return go("contact"),
        _ => {}
    }
    if let Some(route) = route_of(&name) {
        return go(route);
    }
    let pieces = &site(lang).pieces;
    let output = match name.as_str() {
        "echo" => format!("<div class=\"line\">{}</div>", if args.is_empty() { "\u{a0}".into() } else { escape(args) }),
        "date" => {
            let now = time::OffsetDateTime::now_utc();
            let format = time::macros::format_description!(
                "[weekday repr:short] [month repr:short] [day padding:space] [hour]:[minute]:[second] UTC [year]"
            );
            format!("<div class=\"line\">{}</div>", now.format(format).unwrap_or_default())
        }
        "history" | "historique" => String::new(),
        "rm" if args.split(' ').any(|a| a.starts_with('-') && a.contains('r')) => pieces.fragments["rm -rf /"].clone(),
        "uname" if args.split(' ').any(|a| a == "-a" || a == "--all") => pieces.fragments["uname -a"].clone(),
        _ => match pieces.fragments.get(&name) {
            Some(fragment) => fragment.clone(),
            None => pieces.not_found.replace("XCMDX", &escape(first)),
        },
    };
    let lines = format!("{}{}", echo(lang, &line), output);
    html(StatusCode::OK, lang, false, terminal_with(lang, &lines))
}

// Placeholders in the contact pages (set by prerender.py).
const EMPTY_FIELDS: (&str, &str, &str) = ("%NAME%", "%EMAIL%", "%MESSAGE%");
const STATUS: &str = "<!--status-->";

/// What happened to a message sent without JavaScript.
pub enum ContactOutcome {
    Sent,
    /// "name", "email", "message", "too_many" or "failed".
    Problem(&'static str),
}

/// The contact page after a submission without JavaScript: the form with the
/// visitor's text, and the result under it, like the terminal shows it.
pub fn contact_result(lang: Lang, name: &str, email: &str, message: &str, outcome: ContactOutcome) -> Response {
    let site = site(lang);
    let (page, status_html, status) = match outcome {
        ContactOutcome::Sent => ("contact_sent", String::new(), StatusCode::OK),
        ContactOutcome::Problem(key) => {
            let status = if key == "too_many" { StatusCode::TOO_MANY_REQUESTS } else { StatusCode::UNPROCESSABLE_ENTITY };
            (
                "contact",
                site.pieces.contact_errors.get(key).cloned().unwrap_or_default(),
                status,
            )
        }
    };
    let body = site.pages[page]
        .replace(EMPTY_FIELDS.0, &escape(name))
        .replace(EMPTY_FIELDS.1, &escape(email))
        .replace(EMPTY_FIELDS.2, &escape(message))
        .replacen(STATUS, &status_html, 1);
    html(status, lang, false, body)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn negotiates_language() {
        let mut h = HeaderMap::new();
        assert!(Lang::negotiate(&h) == Lang::En);
        h.insert(header::ACCEPT_LANGUAGE, "fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7".parse().unwrap());
        assert!(Lang::negotiate(&h) == Lang::Fr);
        h.insert(header::ACCEPT_LANGUAGE, "de-DE,en;q=0.5,fr;q=0.4".parse().unwrap());
        assert!(Lang::negotiate(&h) == Lang::En);
    }

    #[test]
    fn escapes_html() {
        assert_eq!(escape("<a href=\"x\">'&'</a>"), "&lt;a href=&quot;x&quot;&gt;&#39;&amp;&#39;&lt;/a&gt;");
    }
}
