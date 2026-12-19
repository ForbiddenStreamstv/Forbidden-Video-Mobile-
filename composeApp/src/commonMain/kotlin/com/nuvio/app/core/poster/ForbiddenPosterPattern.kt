package com.nuvio.app.core.poster

/**
 * Forbidden Video's own posters for every account (Dec 18 2026): made by forbiddentv.com/fvposter from
 * the TMDB artwork with our badges (age rating, 4K, Dolby Vision/Atmos, score). The owner designs the
 * look at forbiddentv.com/owner/posters; a Save reaches every account (see PosterLookCheck, which clears
 * saved posters when the look changes). If the website can't make a poster, the original catalog poster
 * is shown instead (CustomPosterFallbackInterceptor). Used whenever a profile hasn't set its own pattern.
 */
const val FORBIDDEN_POSTER_PATTERN =
    "https://forbiddentv.com/fvposter?tmdb_id={tmdb_id?}&imdb_id={imdb_id?}&stremio_id={id}&type={type}&shape={shape}"
