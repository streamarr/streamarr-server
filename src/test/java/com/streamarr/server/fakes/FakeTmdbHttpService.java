package com.streamarr.server.fakes;

import com.streamarr.server.services.metadata.TheMovieDatabaseHttpService;
import com.streamarr.server.services.metadata.TmdbImageDownloader;
import com.streamarr.server.services.metadata.tmdb.TmdbAlternativeTitles;
import com.streamarr.server.services.metadata.tmdb.TmdbApiException;
import com.streamarr.server.services.metadata.tmdb.TmdbSearchResults;
import com.streamarr.server.services.metadata.tmdb.TmdbTvAlternativeTitles;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSearchResults;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSeason;
import com.streamarr.server.services.metadata.tmdb.TmdbTvSeries;
import com.streamarr.server.services.parsers.video.VideoFileParserResult;
import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

public class FakeTmdbHttpService extends TheMovieDatabaseHttpService
    implements TmdbImageDownloader {

  // --- Image downloading ---

  private byte[] imageData;
  private String failOnPath;
  private String interruptOnPath;
  private boolean failAll;
  private final Map<String, IOException> downloadFailures = new HashMap<>();
  private long delayMillis;
  private final AtomicInteger downloadCount = new AtomicInteger();

  // --- Movie search: year (null key = no year) → results, or an interrupt for every search ---
  private final Map<String, TmdbSearchResults> movieSearchResponses = new HashMap<>();
  private InterruptedException movieSearchInterruption;

  // --- TV search: year (null key = no year) → results ---
  private final Map<String, TmdbTvSearchResults> tvSearchResponses = new HashMap<>();

  // --- Movie alternative titles: movieId → titles, failures and the requests TMDB received ---
  private final Map<String, TmdbAlternativeTitles> movieAlternativeTitles = new HashMap<>();
  private final Map<String, IOException> movieAlternativeTitlesFailures = new HashMap<>();
  private final Map<String, InterruptedException> movieAlternativeTitlesInterruptions =
      new HashMap<>();
  private final List<String> movieAlternativeTitlesRequests = new CopyOnWriteArrayList<>();

  // --- TV alternative titles: seriesId → titles, failures and the requests TMDB received ---
  private final Map<String, TmdbTvAlternativeTitles> tvAlternativeTitles = new HashMap<>();
  private final Map<String, IOException> tvAlternativeTitlesFailures = new HashMap<>();
  private final List<String> tvAlternativeTitlesRequests = new CopyOnWriteArrayList<>();

  // --- TV series metadata: seriesId → metadata ---
  private final Map<String, TmdbTvSeries> tvSeriesMetadata = new HashMap<>();

  // --- TV series metadata failures: seriesId → failure ---
  private final Map<String, IOException> tvSeriesMetadataFailures = new HashMap<>();

  // --- TV season details: "seriesId:season" → season ---
  private final Map<String, TmdbTvSeason> tvSeasonDetails = new HashMap<>();

  // --- Season details keys that throw TmdbApiException(404) on first call ---
  private final Set<String> seasonDetailsFirstCallFailures = new HashSet<>();

  // --- TV season details failures: "seriesId:season" → failure ---
  private final Map<String, IOException> tvSeasonDetailsFailures = new HashMap<>();

  // --- Series and season requests answered before TMDB stops answering; null = no limit ---
  private Integer remainingAnswers;

  // --- Runs once, after the next series answer is chosen and before it returns ---
  private Runnable beforeNextTvSeriesMetadataReturns = () -> {};

  public FakeTmdbHttpService() {
    super("", "", "", null, null, null, Clock.systemUTC());
  }

  // --- Image setters ---

  public void setImageData(byte[] imageData) {
    this.imageData = imageData;
  }

  public void setFailOnPath(String path) {
    this.failOnPath = path;
  }

  public void failDownloadWith(String path, IOException failure) {
    downloadFailures.put(path, failure);
  }

  public void setInterruptOnPath(String path) {
    this.interruptOnPath = path;
  }

  public void setFailAll(boolean failAll) {
    this.failAll = failAll;
  }

  public void setDelayMillis(long delayMillis) {
    this.delayMillis = delayMillis;
  }

  public int getDownloadCount() {
    return downloadCount.get();
  }

  // --- Search setters ---

  public void setMovieSearchResponse(String year, TmdbSearchResults results) {
    movieSearchResponses.put(year, results);
  }

  public void setMovieSearchInterruption(InterruptedException interruption) {
    movieSearchInterruption = interruption;
  }

  public void setTvSearchResponse(String year, TmdbTvSearchResults results) {
    tvSearchResponses.put(year, results);
  }

  // --- Alternative title setters ---

  public void setMovieAlternativeTitles(String movieId, TmdbAlternativeTitles titles) {
    movieAlternativeTitles.put(movieId, titles);
  }

  public void setMovieAlternativeTitlesFailure(String movieId, IOException failure) {
    movieAlternativeTitlesFailures.put(movieId, failure);
  }

  public void setMovieAlternativeTitlesInterruption(
      String movieId, InterruptedException interruption) {
    movieAlternativeTitlesInterruptions.put(movieId, interruption);
  }

  public List<String> getMovieAlternativeTitlesRequests() {
    return List.copyOf(movieAlternativeTitlesRequests);
  }

  public void setTvAlternativeTitles(String seriesId, TmdbTvAlternativeTitles titles) {
    tvAlternativeTitles.put(seriesId, titles);
  }

  public void setTvAlternativeTitlesFailure(String seriesId, IOException failure) {
    tvAlternativeTitlesFailures.put(seriesId, failure);
  }

  public List<String> getTvAlternativeTitlesRequests() {
    return List.copyOf(tvAlternativeTitlesRequests);
  }

  // --- Metadata setters ---

  public void setTvSeriesMetadata(String seriesId, TmdbTvSeries series) {
    tvSeriesMetadata.put(seriesId, series);
  }

  public void setTvSeriesMetadataFailure(String seriesId, IOException failure) {
    tvSeriesMetadataFailures.put(seriesId, failure);
  }

  public void clearTvSeriesMetadataFailure(String seriesId) {
    tvSeriesMetadataFailures.remove(seriesId);
  }

  public void setTvSeasonDetails(String seriesId, int seasonNumber, TmdbTvSeason season) {
    tvSeasonDetails.put(seasonDetailKey(seriesId, seasonNumber), season);
  }

  public void setSeasonDetailsFailOnFirstCall(String seriesId, int seasonNumber) {
    seasonDetailsFirstCallFailures.add(seasonDetailKey(seriesId, seasonNumber));
  }

  public void setTvSeasonDetailsFailure(String seriesId, int seasonNumber, IOException failure) {
    tvSeasonDetailsFailures.put(seasonDetailKey(seriesId, seasonNumber), failure);
  }

  public void clearTvSeasonDetailsFailure(String seriesId, int seasonNumber) {
    tvSeasonDetailsFailures.remove(seasonDetailKey(seriesId, seasonNumber));
  }

  public void answerOnlyTheNextRequest() {
    remainingAnswers = 1;
  }

  public void beforeNextTvSeriesMetadataReturns(Runnable action) {
    beforeNextTvSeriesMetadataReturns = action;
  }

  // --- Overrides ---

  @Override
  public byte[] downloadImage(String pathFragment) throws IOException, InterruptedException {
    downloadCount.incrementAndGet();
    if (delayMillis > 0) {
      LockSupport.parkNanos(delayMillis * 1_000_000);
    }
    if (failAll) {
      throw new IOException("Simulated download failure for " + pathFragment);
    }
    if (pathFragment.equals(failOnPath)) {
      throw new IOException("Simulated download failure for " + pathFragment);
    }
    var failure = downloadFailures.get(pathFragment);
    if (failure != null) {
      throw failure;
    }

    if (pathFragment.equals(interruptOnPath)) {
      throw new InterruptedException("Simulated interrupt for " + pathFragment);
    }
    return imageData;
  }

  @Override
  public TmdbSearchResults searchForMovie(VideoFileParserResult videoFileParserResult)
      throws InterruptedException {
    if (movieSearchInterruption != null) {
      throw movieSearchInterruption;
    }

    return movieSearchResponses.get(videoFileParserResult.year());
  }

  @Override
  public TmdbTvSearchResults searchForTvSeries(VideoFileParserResult parserResult) {
    return tvSearchResponses.get(parserResult.year());
  }

  @Override
  public TmdbAlternativeTitles getMovieAlternativeTitles(String movieId)
      throws IOException, InterruptedException {
    movieAlternativeTitlesRequests.add(movieId);
    var failure = movieAlternativeTitlesFailures.get(movieId);
    if (failure != null) {
      throw failure;
    }

    var interruption = movieAlternativeTitlesInterruptions.get(movieId);
    if (interruption != null) {
      throw interruption;
    }

    return movieAlternativeTitles.getOrDefault(
        movieId, TmdbAlternativeTitles.builder().titles(List.of()).build());
  }

  @Override
  public TmdbTvAlternativeTitles getTvSeriesAlternativeTitles(String seriesId) throws IOException {
    tvAlternativeTitlesRequests.add(seriesId);
    var failure = tvAlternativeTitlesFailures.get(seriesId);
    if (failure != null) {
      throw failure;
    }

    return tvAlternativeTitles.getOrDefault(
        seriesId, TmdbTvAlternativeTitles.builder().results(List.of()).build());
  }

  @Override
  public TmdbTvSeries getTvSeriesMetadata(String seriesId) throws IOException {
    var failure = tvSeriesMetadataFailures.get(seriesId);
    if (failure != null) {
      throw failure;
    }

    spendAnswer();
    var answer = tvSeriesMetadata.get(seriesId);
    var action = beforeNextTvSeriesMetadataReturns;
    beforeNextTvSeriesMetadataReturns = () -> {};
    action.run();
    return answer;
  }

  @Override
  public TmdbTvSeason getTvSeasonDetails(String seriesId, int seasonNumber) throws IOException {
    var key = seasonDetailKey(seriesId, seasonNumber);

    if (seasonDetailsFirstCallFailures.remove(key)) {
      throw new TmdbApiException(404, "The resource you requested could not be found.");
    }

    var failure = tvSeasonDetailsFailures.get(key);
    if (failure != null) {
      throw failure;
    }

    spendAnswer();
    return tvSeasonDetails.get(key);
  }

  private void spendAnswer() throws IOException {
    if (remainingAnswers == null) {
      return;
    }

    if (remainingAnswers == 0) {
      throw new IOException("TMDB stopped answering");
    }

    remainingAnswers--;
  }

  private static String seasonDetailKey(String seriesId, int seasonNumber) {
    return seriesId + ":" + seasonNumber;
  }
}
