package com.vidbox.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Core Data layer for Vidbox TV.
 *
 * Interfaces with TMDB and Vidbox streaming providers:
 * - Catalogue: Trending, Now Playing, Platform Originals (Netflix, Amazon, Apple, Disney), Top Rated
 * - Detail: Synopsis, runtime, rating, genres, cast, season/episode listings, recommendations
 * - Streaming: Server resolution across VidLink (Echo), Max, 4K, Vidfast, V2, Vidpro, Premium,
 *   Nxsha, Vidspark, 2Embed, Cinemaos, and Vidbox direct sessions.
 * - History & Watchlist: Local persistence via SharedPreferences with resume positions.
 */
public final class Vb {
    public static final String SITE = "https://vidbox.wtf";
    public static final String TMDB_API = "https://api.themoviedb.org/3";
    public static final String TMDB_KEY = "ef311eb0b9b07b9c73e9fb0a732cc150";
    public static final String IMG_POSTER = "https://image.tmdb.org/t/p/w500";
    public static final String IMG_BACKDROP = "https://image.tmdb.org/t/p/w1280";
    public static final String IMG_STILL = "https://image.tmdb.org/t/p/w300";

    public static final String UA = "Mozilla/5.0 (Linux; Android 14; Google TV) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    public static final String TYPE_MOVIE = "movie";
    public static final String TYPE_TV = "tv";

    private static final long LIST_TTL = 15 * 60_000L;    // 15 minutes
    private static final long DETAIL_TTL = 60 * 60_000L;  // 1 hour
    private static final long GENRE_TTL = 24 * 60 * 60_000L; // 24 hours

    public static final ExecutorService IO = Executors.newFixedThreadPool(4);
    public static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Context app;
    private static SharedPreferences prefs;
    private static final ConcurrentHashMap<String, Object[]> memCache = new ConcurrentHashMap<>();

    private Vb() {}

    public static void init(Context c) {
        if (app == null) {
            app = c.getApplicationContext();
            prefs = app.getSharedPreferences("vidbox_data", Context.MODE_PRIVATE);
        }
    }

    // ---------------------------------------------------------------- models

    public static final class Item {
        public long id;
        public String type; // "movie" or "tv"
        public String title;
        public String overview;
        public String poster;
        public String backdrop;
        public double rating;
        public String year = "";
        public int season = 1;
        public int episode = 1;
        public long resumePosition = 0;
        public long duration = 0;

        public String getPosterUrl() {
            if (poster == null || poster.isEmpty()) return null;
            if (poster.startsWith("http")) return poster;
            return IMG_POSTER + poster;
        }

        public String getBackdropUrl() {
            if (backdrop == null || backdrop.isEmpty()) return getPosterUrl();
            if (backdrop.startsWith("http")) return backdrop;
            return IMG_BACKDROP + backdrop;
        }

        public JSONObject toJson() throws Exception {
            return new JSONObject()
                    .put("id", id)
                    .put("type", type)
                    .put("title", title)
                    .put("overview", overview)
                    .put("poster", poster)
                    .put("backdrop", backdrop)
                    .put("rating", rating)
                    .put("year", year)
                    .put("season", season)
                    .put("episode", episode)
                    .put("resumePosition", resumePosition)
                    .put("duration", duration);
        }

        public static Item fromJson(JSONObject o) {
            if (o == null) return null;
            Item it = new Item();
            it.id = o.optLong("id");
            it.type = o.optString("type", TYPE_MOVIE);
            it.title = o.optString("title", o.optString("name", "Untitled"));
            it.overview = o.optString("overview", "");
            it.poster = o.optString("poster_path", o.optString("poster", ""));
            it.backdrop = o.optString("backdrop_path", o.optString("backdrop", ""));
            it.rating = o.optDouble("vote_average", o.optDouble("rating", 0.0));
            String date = o.optString("release_date", o.optString("first_air_date", o.optString("year", "")));
            it.year = date.length() >= 4 ? date.substring(0, 4) : date;
            it.season = o.optInt("season", 1);
            it.episode = o.optInt("episode", 1);
            it.resumePosition = o.optLong("resumePosition", 0);
            it.duration = o.optLong("duration", 0);
            return it;
        }
    }

    public static final class Detail {
        public Item item;
        public String imdbId;
        public String tagline;
        public int runtime; // in minutes
        public int seasonsCount;
        public int episodesCount;
        public final List<String> genres = new ArrayList<>();
        public final List<String> cast = new ArrayList<>();
        public final List<Season> seasons = new ArrayList<>();
        public final List<Item> similar = new ArrayList<>();

        public static Detail fromJson(JSONObject o, String type) {
            if (o == null) return null;
            Detail d = new Detail();
            d.item = Item.fromJson(o);
            d.item.type = type;
            d.tagline = o.optString("tagline", "");
            d.runtime = o.optInt("runtime", 0);
            if (d.runtime == 0) {
                JSONArray runtimes = o.optJSONArray("episode_run_time");
                if (runtimes != null && runtimes.length() > 0) {
                    d.runtime = runtimes.optInt(0, 45);
                }
            }

            JSONObject ext = o.optJSONObject("external_ids");
            if (ext != null) {
                d.imdbId = ext.optString("imdb_id", null);
            }
            if (d.imdbId == null) {
                d.imdbId = o.optString("imdb_id", null);
            }

            JSONArray gArr = o.optJSONArray("genres");
            if (gArr != null) {
                for (int i = 0; i < gArr.length(); i++) {
                    JSONObject g = gArr.optJSONObject(i);
                    if (g != null) d.genres.add(g.optString("name"));
                }
            }

            JSONObject credits = o.optJSONObject("credits");
            if (credits != null) {
                JSONArray cArr = credits.optJSONArray("cast");
                if (cArr != null) {
                    for (int i = 0; i < Math.min(10, cArr.length()); i++) {
                        JSONObject c = cArr.optJSONObject(i);
                        if (c != null) d.cast.add(c.optString("name"));
                    }
                }
            }

            d.seasonsCount = o.optInt("number_of_seasons", 0);
            d.episodesCount = o.optInt("number_of_episodes", 0);

            JSONArray sArr = o.optJSONArray("seasons");
            if (sArr != null) {
                for (int i = 0; i < sArr.length(); i++) {
                    JSONObject sObj = sArr.optJSONObject(i);
                    if (sObj != null) {
                        int sNum = sObj.optInt("season_number");
                        if (sNum > 0) { // skip season 0 specials for cleaner TV browse
                            Season s = new Season();
                            s.seasonNumber = sNum;
                            s.name = sObj.optString("name", "Season " + sNum);
                            s.episodeCount = sObj.optInt("episode_count", 0);
                            String aired = sObj.isNull("air_date") ? "" : sObj.optString("air_date", "");
                            if (s.episodeCount == 0 || aired.isEmpty()) continue; // announced, not broadcast
                            d.seasons.add(s);
                        }
                    }
                }
            }

            JSONObject sim = o.optJSONObject("recommendations");
            if (sim == null) sim = o.optJSONObject("similar");
            if (sim != null) {
                JSONArray simArr = sim.optJSONArray("results");
                if (simArr != null) {
                    for (int i = 0; i < Math.min(12, simArr.length()); i++) {
                        JSONObject itObj = simArr.optJSONObject(i);
                        if (itObj != null) {
                            Item it = Item.fromJson(itObj);
                            it.type = type;
                            d.similar.add(it);
                        }
                    }
                }
            }
            return d;
        }
    }

    public static final class Season {
        public int seasonNumber;
        public String name;
        public int episodeCount;
        public final List<Episode> episodes = new ArrayList<>();
    }

    public static final class Episode {
        public long id;
        public int seasonNumber;
        public int episodeNumber;
        public String title;
        public String overview;
        public String stillPath;
        public String airDate;

        public String getStillUrl() {
            if (stillPath == null || stillPath.isEmpty()) return null;
            if (stillPath.startsWith("http")) return stillPath;
            return IMG_STILL + stillPath;
        }
    }

    public static final class Genre {
        public int id;
        public String name;

        public Genre(int id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    // ---------------------------------------------------------------- servers / providers

    public static final class Server {
        public final String name;
        public final String countryCode;
        public final String movieUrlTemplate;
        public final String tvUrlTemplate;
        public final boolean requiresImdb;

        public Server(String name, String countryCode, String movieUrlTemplate, String tvUrlTemplate, boolean requiresImdb) {
            this.name = name;
            this.countryCode = countryCode;
            this.movieUrlTemplate = movieUrlTemplate;
            this.tvUrlTemplate = tvUrlTemplate;
            this.requiresImdb = requiresImdb;
        }

        public String buildUrl(String type, long tmdbId, String imdbId, int season, int episode) {
            String id = (requiresImdb && imdbId != null && !imdbId.isEmpty()) ? imdbId : String.valueOf(tmdbId);
            if (TYPE_MOVIE.equals(type)) {
                return movieUrlTemplate.replace("{id}", id);
            } else {
                return tvUrlTemplate.replace("{id}", id)
                        .replace("{season}", String.valueOf(season))
                        .replace("{episode}", String.valueOf(episode));
            }
        }
    }

    /**
     * The stream servers: the ones movies7to.net (123moviesgot.pages.dev) lists, in its order
     * (VidEasy is the default), then the ones the app had before that it does not list, then players
     * from the owner's list of sites. The order is where a server starts; {@link #serverOrder} then moves servers
     * that work, give a sharp picture and start quickly ahead of the rest.
     */
    public static final List<Server> SERVERS = Collections.unmodifiableList(Arrays.asList(
            new Server("VidEasy", "",
                    "https://player.videasy.net/movie/{id}",
                    "https://player.videasy.net/tv/{id}/{season}/{episode}",
                    false),
            new Server("Cinezo", "",
                    "https://player.cinezo.live/embed/movie/{id}",
                    "https://player.cinezo.live/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("CineSrc", "",
                    "https://cinesrc.st/embed/movie/{id}",
                    "https://cinesrc.st/embed/tv/{id}?s={season}&e={episode}",
                    false),
            new Server("PeeStream", "",
                    "https://peestream.in/embed/?tmdbId={id}&type=movie",
                    "https://peestream.in/embed/?tmdbId={id}&type=show&season={season}&episode={episode}",
                    false),
            new Server("FlaxMovies", "",
                    "https://flaxmovies.xyz/embed/movie/{id}",
                    "https://flaxmovies.xyz/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("MoviesAPI", "",
                    "https://moviesapi.to/movie/{id}",
                    "https://moviesapi.to/tv/{id}-{season}-{episode}",
                    false),
            new Server("VidLink", "",
                    "https://vidlink.pro/movie/{id}",
                    "https://vidlink.pro/tv/{id}/{season}/{episode}",
                    false),
            new Server("111Movies", "",
                    "https://111movies.com/movie/{id}",
                    "https://111movies.com/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidZee", "",
                    "https://player.vidzee.wtf/embed/movie/{id}",
                    "https://player.vidzee.wtf/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("AutoEmbed", "",
                    "https://player.autoembed.cc/embed/movie/{id}",
                    "https://player.autoembed.cc/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("VixSrc", "",
                    "https://vixsrc.to/movie/{id}",
                    "https://vixsrc.to/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidLove", "",
                    "https://player.vidlove.cc/embed/movie/{id}",
                    "https://player.vidlove.cc/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidFast", "",
                    "https://vidfast.vc/movie/{id}",
                    "https://vidfast.vc/tv/{id}/{season}/{episode}",
                    false),
            new Server("Filmu", "",
                    "https://embed.filmu.in/movie/{id}",
                    "https://embed.filmu.in/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidCore", "",
                    "https://vidcore.net/movie/{id}?theme=%23E50914",
                    "https://vidcore.net/tv/{id}/{season}/{episode}?theme=%23E50914",
                    false),
            new Server("VAPlayer", "",
                    "https://vaplayer.ru/embed/movie/{id}?skin=netflix&color=ff0000",
                    "https://vaplayer.ru/embed/tv/{id}/{season}/{episode}?skin=netflix&color=ff0000",
                    false),
            new Server("Vares", "",
                    "https://vares.app/movie/{id}",
                    "https://vares.app/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidKing", "",
                    "https://www.vidking.net/embed/movie/{id}",
                    "https://www.vidking.net/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidBolt", "",
                    "https://vidbolt.xyz/movie/{id}",
                    "https://vidbolt.xyz/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidNest", "",
                    "https://vidnest.fun/movie/{id}",
                    "https://vidnest.fun/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidSrc.su", "",
                    "https://vidsrc.su/movie/{id}?autoplay=true&colour=E50914",
                    "https://vidsrc.su/tv/{id}/{season}/{episode}?autoplay=true&colour=E50914",
                    false),
            new Server("VidGod", "",
                    "https://vidgod.net/movie/{id}",
                    "https://vidgod.net/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidSrc.me", "",
                    "https://vidsrc.me/embed/movie?tmdb={id}",
                    "https://vidsrc.me/embed/tv?tmdb={id}&season={season}&episode={episode}",
                    false),
            new Server("1Embed", "",
                    "https://1embed.cc/embed/movie/{id}",
                    "https://1embed.cc/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("2Embed", "",
                    "https://www.2embed.cc/embed/{id}",
                    "https://www.2embed.cc/embedtv/{id}&s={season}&e={episode}",
                    false),
            new Server("Mapple", "",
                    "https://mapple.uk/watch/movie/{id}",
                    "https://mapple.uk/watch/tv/{id}-{season}-{episode}",
                    false),
            new Server("PrimeSrc", "",
                    "https://primesrc.me/embed/movie?tmdb={id}",
                    "https://primesrc.me/embed/tv?tmdb={id}&season={season}&episode={episode}",
                    false),
            new Server("MultiEmbed", "",
                    "https://multiembed.mov/?video_id={id}&tmdb=1",
                    "https://multiembed.mov/?video_id={id}&tmdb=1&s={season}&e={episode}",
                    false),
            new Server("Vidup", "",
                    "https://vidup.to/movie/{id}?autoPlay=true",
                    "https://vidup.to/tv/{id}/{season}/{episode}?autoPlay=true",
                    false),
            new Server("Peachify", "",
                    "https://peachify.pro/embed/movie/{id}",
                    "https://peachify.pro/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("Vidrock", "",
                    "https://vidrock.ru/movie/{id}",
                    "https://vidrock.ru/tv/{id}/{season}/{episode}",
                    false),
            new Server("Nontongo", "",
                    "https://www.nontongo.win/embed/movie/{id}",
                    "https://www.nontongo.win/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("Mov2Day", "",
                    "https://cdn.mov2day.xyz/embed/movie/{id}",
                    "https://cdn.mov2day.xyz/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("Frembed Asia", "",
                    "https://frembed.uno/embed/movie/{id}",
                    "https://frembed.uno/embed/serie/{id}?sa={season}&epi={episode}",
                    false),
            new Server("Rivestream", "",
                    "https://rivestream.org/embed?type=movie&id={id}",
                    "https://rivestream.org/embed?type=tv&id={id}&season={season}&episode={episode}",
                    false),
            // Servers the app had before that the site does not list.
            new Server("Max (YTHD)", "US",
                    "https://ythd.org/embed/{id}",
                    "https://ythd.org/embed/{id}/{season}-{episode}",
                    false),
            new Server("4K (Vidrift)", "GB",
                    "https://embed.vidrift.net/embed/movie/{id}?autoplay=true",
                    "https://embed.vidrift.net/embed/tv/{id}/{season}/{episode}?autoplay=true",
                    false),
            new Server("Premium (Vidy)", "US",
                    "https://www.vidy.st/movie/{id}?color=38BDF8&autoplay=true",
                    "https://www.vidy.st/tv/{id}/{season}/{episode}?color=38BDF8&nextEpisode=true&autoplayNextEpisode=true&autoplay=true",
                    false),
            new Server("Nxsha", "US",
                    "https://nxsha.space/embed/movie/{id}?lang=en&autoplay=true&sub=en",
                    "https://nxsha.space/embed/tv/{id}/{season}/{episode}?lang=en&autoplay=true&sub=en",
                    false),
            new Server("Vidspark", "AU",
                    "https://vidnest.pro/movie/{id}?autoplay=true",
                    "https://vidnest.pro/tv/{id}/{season}/{episode}?autoplay=true",
                    false),
            new Server("2Embed", "AU",
                    "https://2embed.stream/embed/movie/{id}",
                    "https://www.2embed.stream/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("Cinemaos", "US",
                    "https://cinemaos.tech/player/{id}",
                    "https://cinemaos.tech/player/{id}/{season}/{episode}",
                    false),
            // Players from the owner's list of sites (1Waves, RiveStream, LeMovie, popcorn, ...),
            // each checked to answer for a film and an episode on 2026-12-06.
            new Server("VidSrc.sh", "",
                    "https://vidsrc.sh/embed/movie/{id}",
                    "https://vidsrc.sh/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("Viduki 1", "",
                    "https://www.viduki.net/1/movie/{id}",
                    "https://www.viduki.net/1/tv/{id}/{season}/{episode}",
                    false),
            new Server("Viduki 2", "",
                    "https://www.viduki.net/2/movie/{id}",
                    "https://www.viduki.net/2/tv/{id}/{season}/{episode}",
                    false),
            new Server("Viduki 3", "",
                    "https://www.viduki.net/3/movie/{id}",
                    "https://www.viduki.net/3/tv/{id}/{season}/{episode}",
                    false),
            new Server("Viduki 4", "",
                    "https://www.viduki.net/4/movie/{id}",
                    "https://www.viduki.net/4/tv/{id}/{season}/{episode}",
                    false),
            new Server("Vidly", "",
                    "https://vidly.pro/movie/{id}",
                    "https://vidly.pro/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidJoy", "",
                    "https://vidjoy.pro/embed/movie/{id}",
                    "https://vidjoy.pro/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("AnyEmbed", "",
                    "https://anyembed.xyz/movie/{id}",
                    "https://anyembed.xyz/tv/{id}/{season}/{episode}",
                    false),
            new Server("123Embed", "",
                    "https://play2.123embed.net/movie/{id}",
                    "https://play2.123embed.net/tv/{id}/{season}/{episode}",
                    false),
            new Server("Vumeto", "",
                    "https://vumeto.xyz/embed/movie/{id}",
                    "https://vumeto.xyz/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidSrc.rip", "",
                    "https://vidsrc.rip/embed/movie/{id}",
                    "https://vidsrc.rip/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidSrc.nl", "",
                    "https://player.vidsrc.nl/embed/movie/{id}",
                    "https://player.vidsrc.nl/embed/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidFast.pro", "",
                    "https://vidfast.pro/movie/{id}",
                    "https://vidfast.pro/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidRock.to", "",
                    "https://vidrock.to/movie/{id}",
                    "https://vidrock.to/tv/{id}/{season}/{episode}",
                    false),
            new Server("VidRock.net", "",
                    "https://vidrock.net/movie/{id}",
                    "https://vidrock.net/tv/{id}/{season}/{episode}",
                    false),
            new Server("Vidrift.in", "",
                    "https://embed.vidrift.in/embed/movie/{id}",
                    "https://embed.vidrift.in/embed/tv/{id}/{season}/{episode}",
                    false)
    ));

    // ---------------------------------------------------------------- background work

    public interface Job<T> {
        T run() throws Exception;
    }

    public interface Done<T> {
        /** On the main thread: the result, or {@code null} and the error. */
        void done(T result, Exception error);
    }

    public static <T> void async(final Job<T> job, final Done<T> done) {
        IO.execute(() -> {
            T out = null;
            Exception err = null;
            try {
                out = job.run();
            } catch (Exception e) {
                err = e;
            }
            final T o = out;
            final Exception e = err;
            MAIN.post(() -> done.done(o, e));
        });
    }

    // ---------------------------------------------------------------- catalogue (TMDB)

    public static final class Page {
        public final List<Item> items = new ArrayList<>();
        public int totalPages = 1;
    }

    private static String api(String path) {
        return TMDB_API + path + (path.contains("?") ? "&" : "?") + "api_key=" + TMDB_KEY;
    }

    /** One page of a TMDB list, e.g. {@code /trending/movie/day} or {@code /discover/tv?with_genres=18}. */
    public static Page list(String path, String type, int page) throws Exception {
        JSONObject obj = new JSONObject(httpGetCached(api(path) + "&page=" + page, LIST_TTL));
        Page out = new Page();
        out.totalPages = Math.min(obj.optInt("total_pages", 1), 500); // TMDB serves no page past 500
        JSONArray results = obj.optJSONArray("results");
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject o = results.optJSONObject(i);
            if (o == null) continue;
            String t = type != null ? type : o.optString("media_type", "");
            if (!TYPE_MOVIE.equals(t) && !TYPE_TV.equals(t)) continue; // search also returns people
            Item it = Item.fromJson(o);
            it.type = t;
            if (it.poster != null && !it.poster.isEmpty()) out.items.add(it);
        }
        return out;
    }

    public static Page popular(String type, int page, int genreId) throws Exception {
        return list("/discover/" + type + "?sort_by=popularity.desc" + (genreId > 0 ? "&with_genres=" + genreId : ""),
                type, page);
    }

    public static Page search(String query, int page) throws Exception {
        return list("/search/multi?query=" + URLEncoder.encode(query, "UTF-8"), null, page);
    }

    public static Detail detail(String type, long id) throws Exception {
        String url = api("/" + type + "/" + id + "?append_to_response=external_ids,credits,recommendations,similar");
        return Detail.fromJson(new JSONObject(httpGetCached(url, DETAIL_TTL)), type);
    }

    /** The episodes of one season that have already been broadcast. */
    public static List<Episode> episodes(long tvId, int seasonNumber) throws Exception {
        JSONObject obj = new JSONObject(httpGetCached(api("/tv/" + tvId + "/season/" + seasonNumber), DETAIL_TTL));
        JSONArray arr = obj.optJSONArray("episodes");
        String today = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
        List<Episode> list = new ArrayList<>();
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Episode ep = new Episode();
            ep.id = o.optLong("id");
            ep.seasonNumber = o.optInt("season_number", seasonNumber);
            ep.episodeNumber = o.optInt("episode_number", i + 1);
            ep.title = o.optString("name", "Episode " + ep.episodeNumber);
            ep.overview = o.optString("overview", "");
            ep.stillPath = o.optString("still_path", "");
            ep.airDate = o.isNull("air_date") ? "" : o.optString("air_date", "");
            if (ep.airDate.isEmpty() || ep.airDate.compareTo(today) > 0) continue;
            list.add(ep);
        }
        return list;
    }

    public static List<Genre> genres(String type) throws Exception {
        JSONObject obj = new JSONObject(httpGetCached(api("/genre/" + type + "/list"), GENRE_TTL));
        JSONArray arr = obj.optJSONArray("genres");
        List<Genre> list = new ArrayList<>();
        for (int i = 0; arr != null && i < arr.length(); i++) {
            JSONObject g = arr.optJSONObject(i);
            if (g != null) list.add(new Genre(g.optInt("id"), g.optString("name")));
        }
        return list;
    }

    // ---------------------------------------------------------------- watch progress

    public static SharedPreferences prefs() {
        return prefs;
    }

    /** The key one film or one episode keeps its position under. */
    public static String playKey(String type, long id, int season, int episode) {
        return TYPE_TV.equals(type) ? "t" + id + "_" + season + "_" + episode : "m" + id;
    }

    /** Milliseconds watched; 0 if never started; -1 if watched to the end. */
    public static long position(String key) {
        return prefs == null ? 0 : prefs.getLong("pos_" + key, 0);
    }

    public static long duration(String key) {
        return prefs == null ? 0 : prefs.getLong("dur_" + key, 0);
    }

    public static void savePosition(String key, long pos, long dur) {
        if (prefs == null || dur <= 0) return;
        boolean finished = pos >= dur - Math.max(60_000, dur / 20); // the credits count as the end
        prefs.edit().putLong("pos_" + key, finished ? -1 : Math.max(pos, 1)).putLong("dur_" + key, dur).apply();
    }

    public static void clearPosition(String key) {
        if (prefs != null) prefs.edit().remove("pos_" + key).apply();
    }

    /** Season and episode last played of a series, or null. */
    public static int[] lastEpisode(long tvId) {
        String s = prefs == null ? null : prefs.getString("last_" + tvId, null);
        if (s == null) return null;
        try {
            String[] p = s.split("_");
            return new int[]{Integer.parseInt(p[0]), Integer.parseInt(p[1])};
        } catch (Exception e) {
            return null;
        }
    }

    /** Put a title at the front of "Continue watching" (and remember which episode it was). */
    public static synchronized void touchRecent(Item item, int season, int episode) {
        if (item == null || prefs == null) return;
        try {
            item.season = season;
            item.episode = episode;
            String key = "prog_" + item.type + "_" + item.id;
            JSONArray old = new JSONArray(prefs.getString("recent_keys", "[]"));
            JSONArray updated = new JSONArray();
            updated.put(key);
            for (int i = 0; i < old.length() && updated.length() < 20; i++) {
                if (!key.equals(old.optString(i))) updated.put(old.optString(i));
            }
            SharedPreferences.Editor e = prefs.edit().putString(key, item.toJson().toString())
                    .putString("recent_keys", updated.toString());
            if (TYPE_TV.equals(item.type)) e.putString("last_" + item.id, season + "_" + episode);
            e.apply();
        } catch (Exception ignored) {
        }
    }

    /** Titles in progress, most recent first; a film watched to the end drops out. */
    public static synchronized List<Item> getContinueWatching() {
        List<Item> list = new ArrayList<>();
        if (prefs == null) return list;
        try {
            JSONArray arr = new JSONArray(prefs.getString("recent_keys", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                String json = prefs.getString(arr.optString(i), null);
                if (json == null) continue;
                Item it = Item.fromJson(new JSONObject(json));
                String key = playKey(it.type, it.id, it.season, it.episode);
                long pos = position(key);
                if (pos == -1 && TYPE_MOVIE.equals(it.type)) continue;
                it.resumePosition = Math.max(pos, 0);
                it.duration = duration(key);
                list.add(it);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    /** Take a title out of "Continue watching", with where it was left off (episodes keep their marks). */
    public static synchronized void forgetRecent(Item it) {
        if (it == null || prefs == null) return;
        try {
            String key = "prog_" + it.type + "_" + it.id;
            JSONArray old = new JSONArray(prefs.getString("recent_keys", "[]")), kept = new JSONArray();
            for (int i = 0; i < old.length(); i++) if (!key.equals(old.optString(i))) kept.put(old.optString(i));
            SharedPreferences.Editor e = prefs.edit().putString("recent_keys", kept.toString()).remove(key);
            String at = playKey(it.type, it.id, it.season, it.episode);
            if (TYPE_TV.equals(it.type)) e.remove("last_" + it.id);
            if (position(at) > 0) e.remove("pos_" + at).remove("dur_" + at);
            e.apply();
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- watchlist

    public static synchronized boolean isInWatchlist(long id, String type) {
        return prefs != null && prefs.contains("watch_" + type + "_" + id);
    }

    public static synchronized void toggleWatchlist(Item item) {
        if (item == null || prefs == null) return;
        String key = "watch_" + item.type + "_" + item.id;
        try {
            if (prefs.contains(key)) prefs.edit().remove(key).apply();
            else prefs.edit().putString(key, item.toJson().put("added", System.currentTimeMillis()).toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** The watchlist, newest addition first. */
    public static synchronized List<Item> getWatchlist() {
        List<Item> list = new ArrayList<>();
        if (prefs == null) return list;
        final Map<Item, Long> added = new HashMap<>();
        try {
            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                if (!entry.getKey().startsWith("watch_")) continue;
                JSONObject o = new JSONObject((String) entry.getValue());
                Item it = Item.fromJson(o);
                added.put(it, o.optLong("added", 0));
                list.add(it);
            }
        } catch (Exception ignored) {
        }
        Collections.sort(list, (a, b) -> Long.compare(added.get(b), added.get(a)));
        return list;
    }

    // ---------------------------------------------------------------- stream server choice

    /** Index in {@link #SERVERS} of the server the viewer pinned, or -1 for "automatic". */
    private static final long FAIL_MEMORY_MS = 6 * 60 * 60_000L;

    /** Record how a server did: it played after {@code startMs}, or it gave nothing. */
    public static void serverResult(int index, boolean ok, long startMs) {
        if (prefs == null) return;
        String n = SERVERS.get(index).name;
        SharedPreferences.Editor e = prefs.edit();
        if (ok) {
            long old = prefs.getLong("srv_ms_" + n, 0);
            e.putLong("srv_ms_" + n, old == 0 ? startMs : (old + startMs) / 2).putInt("srv_fail_" + n, 0);
        } else {
            e.putInt("srv_fail_" + n, recentFails(n) + 1).putLong("srv_failat_" + n, System.currentTimeMillis());
        }
        e.apply();
    }

    /** Failures in a row, forgotten after six hours so a server that was down gets another chance. */
    private static int recentFails(String name) {
        if (System.currentTimeMillis() - prefs.getLong("srv_failat_" + name, 0) > FAIL_MEMORY_MS) return 0;
        return prefs.getInt("srv_fail_" + name, 0);
    }

    /** Remember the picture height a server's stream played at (the best seen in the last two weeks). */
    public static void serverQuality(int index, int height) {
        if (prefs == null || index < 0 || height <= 0) return;
        String n = SERVERS.get(index).name;
        boolean fresh = System.currentTimeMillis() - prefs.getLong("srv_hat_" + n, 0) < 14L * 24 * 3600_000L;
        int old = fresh ? prefs.getInt("srv_h_" + n, 0) : 0;
        if (height >= old) prefs.edit().putInt("srv_h_" + n, height).putLong("srv_hat_" + n, System.currentTimeMillis()).apply();
    }

    /** How far down the list a server's picture puts it: none for 1080p and up, more the smaller it is. */
    /**
     * Record how smoothly a server played: of {@code playMs + bufMs} spent wanting to watch,
     * {@code bufMs} was spent stuck loading (not counting the moments after a seek or the start).
     * Kept as a running average, recent sessions counting most.
     */
    public static void serverSmooth(int index, long playMs, long bufMs) {
        if (prefs == null || index < 0 || playMs + bufMs <= 0) return;
        String n = SERVERS.get(index).name;
        float f = bufMs / (float) (playMs + bufMs);
        float old = prefs.getFloat("srv_stall_" + n, -1f);
        prefs.edit().putFloat("srv_stall_" + n, old < 0 ? f : old * 0.6f + f * 0.4f).apply();
    }

    /**
     * How far down the list a server goes, from what has been seen of it. In the owner's order of
     * importance, so each weighs more than the next can:
     *   1. smooth: time spent stuck loading while watching (up to 300 000), and how fast it starts
     *      (up to 45 000);
     *   2. quality: the picture height it played at (up to 140 000);
     *   3. subtitles of its own, while subtitles are on (up to 50 000).
     * What is not known yet costs a middle amount, so an untried server is tried before one known
     * to be poor, but after one known to be good.
     */
    static long serverPenalty(String n, boolean subsWanted) {
        long p = 0;
        float stall = prefs.getFloat("srv_stall_" + n, -1f);
        if (stall < 0) p += 40_000;
        else if (stall >= 0.05f) p += 300_000;
        else if (stall >= 0.02f) p += 150_000;
        else if (stall >= 0.005f) p += 60_000;
        long ms = prefs.getLong("srv_ms_" + n, 0);
        p += ms > 0 ? Math.min(ms, 90_000) / 2 : 45_000;
        int h = prefs.getInt("srv_h_" + n, 0);
        if (h == 0) p += 40_000;
        else if (h >= 1000) p += 0;
        else if (h >= 700) p += 80_000;
        else p += 140_000;
        if (subsWanted) {
            int sub = prefs.getInt("srv_subs_" + n, -1);
            p += sub < 0 ? 20_000 : sub == 0 ? 50_000 : 0;
        }
        return p;
    }

    /** One line about what is known of a server, for the server list: "1080p · smooth · subtitles". */
    public static String serverSummary(int index) {
        if (prefs == null) return "";
        String n = SERVERS.get(index).name;
        List<String> parts = new ArrayList<>();
        int h = prefs.getInt("srv_h_" + n, 0);
        if (h > 0) parts.add(h + "p");
        float stall = prefs.getFloat("srv_stall_" + n, -1f);
        if (stall >= 0) parts.add(stall < 0.005f ? "smooth" : stall < 0.02f ? "some loading" : "stalls");
        int sub = prefs.getInt("srv_subs_" + n, -1);
        if (sub >= 0) parts.add(sub == 1 ? "subtitles" : "no subtitles");
        if (recentFails(n) > 0) parts.add("failed lately");
        if (parts.isEmpty()) return "not tried yet";
        return android.text.TextUtils.join("  ·  ", parts);
    }

    /** Remember whether a server's stream carried subtitles of its own (the only ones whose timing can be checked). */
    public static void serverHasSubs(int index, boolean has) {
        if (prefs == null || index < 0) return;
        prefs.edit().putInt("srv_subs_" + SERVERS.get(index).name, has ? 1 : 0).apply();
    }

    /** True, false, or null if not known yet. */
    public static Boolean serverHasSubs(int index) {
        if (prefs == null) return null;
        int v = prefs.getInt("srv_subs_" + SERVERS.get(index).name, -1);
        return v < 0 ? null : v == 1;
    }

    /**
     * The servers in the order to try them now: those
     * that have not been failing, ranked by {@link #serverPenalty} (smooth, then sharp, then with
     * subtitles of their own); list order breaks ties; ones never tried keep their list order
     * after the proven ones.
     */
    public static List<Integer> serverOrder() {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < SERVERS.size(); i++) out.add(i);
        if (prefs == null) return out;
        final boolean subsWanted = prefs.getInt("sub_mode", 2) != 0;
        final long[] rank = new long[out.size()];
        for (int i = 0; i < rank.length; i++) {
            String n = SERVERS.get(i).name;
            // Failing lately puts it after every working one; then smooth, sharp, with subtitles.
            rank[i] = recentFails(n) * 1_000_000L + serverPenalty(n, subsWanted) + i;
        }
        Collections.sort(out, (a, b) -> Long.compare(rank[a], rank[b]));
        return out;
    }

    /** Remember whether a server's page gave its stream away on its own, with nothing clicked or played. */
    public static void serverSilent(int index, boolean gave) {
        if (prefs == null || index < 0) return;
        String n = SERVERS.get(index).name;
        prefs.edit().putInt("srv_sil_" + n, gave ? 1 : 0).putLong("srv_silat_" + n, System.currentTimeMillis()).apply();
    }

    /** Remember the server a title last played from: its other episodes are usually there too. */
    public static void titleServer(String type, long id, int index) {
        if (prefs == null || index < 0) return;
        prefs.edit().putString("win_" + type + "_" + id, SERVERS.get(index).name).apply();
    }

    /**
     * The servers in the order to look at them when a film is started: the one this title last
     * played from, then those that have given their stream away before (best first, by
     * {@link #serverPenalty}), then the ones never looked at, in list order, then those that
     * gave nothing last time (after a day they count as never looked at again), and last the
     * ones that failed in the last hours.
     */
    public static List<Integer> scoutOrder(String type, long id) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < SERVERS.size(); i++) out.add(i);
        if (prefs == null) return out;
        final String won = prefs.getString("win_" + type + "_" + id, "");
        final boolean subsWanted = prefs.getInt("sub_mode", 2) != 0;
        final long now = System.currentTimeMillis();
        final long[] rank = new long[out.size()];
        for (int i = 0; i < rank.length; i++) {
            String n = SERVERS.get(i).name;
            int sil = now - prefs.getLong("srv_silat_" + n, 0) < 24 * 3600_000L || prefs.getInt("srv_sil_" + n, -1) == 1
                    ? prefs.getInt("srv_sil_" + n, -1) : -1;
            long r = sil == 1 ? serverPenalty(n, subsWanted) : sil < 0 ? 1_000_000L : 2_000_000L;
            r += recentFails(n) * 3_000_000L + i;
            rank[i] = n.equals(won) && recentFails(n) == 0 ? -1 : r;
        }
        Collections.sort(out, (a, b) -> Long.compare(rank[a], rank[b]));
        return out;
    }

    /** "1:02:03" or "2:03". */
    public static String time(long ms) {
        long s = Math.max(ms, 0) / 1000;
        return s >= 3600 ? String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }

    // ---------------------------------------------------------------- http helpers

    public static String httpGetCached(String urlStr, long ttl) throws Exception {
        String key = md5(urlStr);
        Object[] hit = memCache.get(key);
        long now = System.currentTimeMillis();
        if (hit != null && (now - (Long) hit[0]) < ttl) {
            return (String) hit[1];
        }

        // Check disk cache
        if (app != null) {
            File disk = new File(app.getCacheDir(), "vb_" + key);
            if (disk.exists() && (now - disk.lastModified()) < ttl) {
                try (InputStream in = new FileInputStream(disk)) {
                    String cached = new String(readAll(in), "UTF-8");
                    memCache.put(key, new Object[]{now, cached});
                    return cached;
                } catch (Exception ignored) {}
            }
        }

        // Fetch fresh
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json");
        int code = c.getResponseCode();
        if (code != 200) {
            c.disconnect();
            throw new java.io.IOException("The catalogue answered with error " + code + ".");
        }
        try (InputStream in = c.getInputStream()) {
            String res = new String(readAll(in), "UTF-8");
            memCache.put(key, new Object[]{now, res});
            if (app != null) {
                try (OutputStream out = new FileOutputStream(new File(app.getCacheDir(), "vb_" + key))) {
                    out.write(res.getBytes("UTF-8"));
                } catch (Exception ignored) {}
            }
            return res;
        } finally {
            c.disconnect();
        }
    }

    public static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) != -1) {
            out.write(buf, 0, r);
        }
        return out.toByteArray();
    }

    /** A file in the app's cache folder. */
    public static File cacheFile(String name) {
        return new File(app.getCacheDir(), name);
    }

    public static String md5(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }
}
