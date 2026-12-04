#!/usr/bin/env python3
"""Comprueba las rutas públicas de VeoHentai mediante solicitudes HTML."""

import argparse
from dataclasses import dataclass, field
from html.parser import HTMLParser
import sys
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urljoin, urlsplit
from urllib.request import Request, urlopen


BASE_URL = "https://veohentai.com/"
TIMEOUT = 10


@dataclass
class Link:
    path: str
    title: list = field(default_factory=list)
    has_image: bool = False


class Page(HTMLParser):
    def __init__(self, markup):
        super().__init__()
        self.links = []
        self.heading = []
        self.players = set()
        self.current_link = None
        self.in_heading = False
        self.in_card_title = False
        self.feed(markup)
        self.close()

    def handle_starttag(self, tag, attributes):
        attrs = dict(attributes)
        if tag == "a" and attrs.get("href"):
            url = urlsplit(urljoin(BASE_URL, attrs["href"]))
            if url.hostname == urlsplit(BASE_URL).hostname:
                self.current_link = Link(url.path)
                self.links.append(self.current_link)
        elif tag == "h1":
            self.in_heading = True
        elif self.current_link and tag in ("h2", "h3", "h4"):
            self.in_card_title = True
        elif self.current_link and tag == "img" and attrs.get("src"):
            self.current_link.has_image = True
        elif tag == "iframe" and attrs.get("src"):
            player = urlsplit(urljoin(BASE_URL, attrs["src"]))
            if player.hostname == "hentaiplayer.com" and player.path.startswith("/v/"):
                self.players.add(player.geturl())

    def handle_endtag(self, tag):
        if tag == "a":
            self.current_link = None
            self.in_card_title = False
        elif tag == "h1":
            self.in_heading = False
        elif tag in ("h2", "h3", "h4"):
            self.in_card_title = False

    def handle_data(self, text):
        if self.in_heading:
            self.heading.append(text)
        if self.current_link and self.in_card_title:
            self.current_link.title.append(text)

    def cards(self):
        return {
            link.path: " ".join(link.title).strip()
            for link in self.links
            if link.path.startswith(("/ver/", "/serie/"))
            and link.has_image
            and " ".join(link.title).strip()
        }

    def paths(self, prefix):
        return list(dict.fromkeys(link.path for link in self.links if link.path.startswith(prefix)))


def check(label, path, inspect):
    request = Request(
        urljoin(BASE_URL, path),
        headers={"Accept": "text/html", "User-Agent": "Mozilla/5.0"},
    )
    try:
        with urlopen(request, timeout=TIMEOUT) as response:
            if response.headers.get_content_type() != "text/html":
                print(f"{label} | HTTP {response.status} | respuesta distinta de HTML")
                return False
            encoding = response.headers.get_content_charset() or "utf-8"
            page = Page(response.read().decode(encoding, errors="replace"))
            passed, details = inspect(page)
            print(f"{label} | HTTP {response.status} | {details}")
            return passed
    except HTTPError as error:
        print(f"{label} | HTTP {error.code} | {error.reason}")
    except (URLError, TimeoutError, OSError) as error:
        print(f"{label} | error de conexión | {error}")
    return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--query", help="Texto de búsqueda para comprobar que devuelve fichas")
    args = parser.parse_args()
    popular_cards = {}
    latest_cards = {}
    series_paths = []

    def collect_cards(destination):
        def inspect(page):
            destination.update(page.cards())
            return bool(destination), f"{len(destination)} fichas con título y portada"
        return inspect

    def second_page(previous):
        def inspect(page):
            cards = page.cards()
            new_cards = cards.keys() - previous.keys()
            return bool(new_cards), f"{len(cards)} fichas, {len(new_cards)} nuevas"
        return inspect

    def inspect_episode(page):
        series_paths.extend(page.paths("/serie/"))
        has_heading = bool(" ".join(page.heading).strip())
        return has_heading and bool(page.players), f"título presente: {has_heading}, reproductores: {len(page.players)}"

    def inspect_series(page):
        has_heading = bool(" ".join(page.heading).strip())
        episodes = page.paths("/ver/")
        return has_heading and bool(episodes), f"título presente: {has_heading}, enlaces a episodios: {len(episodes)}"

    def inspect_search(page):
        count = len(page.cards())
        return count > 0, f"{count} fichas con título y portada"

    checks = [
        check("Populares", "/explorar/?orden=vistas", collect_cards(popular_cards)),
        check("Últimos", "/", collect_cards(latest_cards)),
        check("Populares, página 2", "/explorar/?orden=vistas&pagina=2", second_page(popular_cards)),
        check("Últimos, página 2", "/page/2/", second_page(latest_cards)),
    ]
    cards = {**popular_cards, **latest_cards}
    sample = next((path for path in cards if path.startswith("/ver/")), None)
    if args.query or sample:
        query = args.query or cards[sample].split()[0]
        checks.append(check("Búsqueda", "/buscar/?" + urlencode({"q": query}), inspect_search))
    else:
        print("Búsqueda | no se encontró una ficha de muestra")
        checks.append(False)

    if sample:
        checks.append(check("Ficha y reproductor", sample, inspect_episode))
        if series_paths:
            checks.append(check("Episodios de una serie", series_paths[0], inspect_series))
    else:
        print("Ficha y reproductor | no se encontró un episodio de muestra")
        checks.append(False)

    return 0 if all(checks) else 1


if __name__ == "__main__":
    sys.exit(main())
