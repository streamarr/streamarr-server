#!/usr/bin/env python3
"""Answer the two TMDB requests of one movie match, for whatever title the server searches."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from urllib.parse import parse_qs, urlparse

titles = []


def search(query):
    title = query.get("query", [""])[0]
    year = query.get("year", query.get("primary_release_year", ["2024"]))[0]
    if title not in titles:
        titles.append(title)
    movie = {"id": titles.index(title) + 1, "title": title, "original_title": title,
             "release_date": f"{year}-01-01", "popularity": 1.0, "vote_count": 1, "vote_average": 5.0}
    return {"page": 1, "results": [movie], "total_results": 1, "total_pages": 1}


def details(movie_id):
    if not 0 < movie_id <= len(titles):
        return None
    title = titles[movie_id - 1]
    return {"id": movie_id, "title": title, "original_title": title, "release_date": "2024-01-01",
            "overview": "", "runtime": 10, "genres": [], "production_companies": [],
            "credits": {"id": movie_id, "cast": [], "crew": []}, "release_dates": {"results": []}}


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        url = urlparse(self.path)
        name = url.path.rsplit("/", 1)[-1]
        body = None
        if url.path.endswith("/search/movie"):
            body = search(parse_qs(url.query))
        elif url.path.rsplit("/", 2)[-2] == "movie" and name.isdigit():
            body = details(int(name))
        payload = json.dumps(body or {"status_code": 34}).encode()
        self.send_response(200 if body else 404)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


if __name__ == "__main__":
    ThreadingHTTPServer(("", 8080), Handler).serve_forever()
