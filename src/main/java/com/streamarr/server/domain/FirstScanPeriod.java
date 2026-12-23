package com.streamarr.server.domain;

/** Whether a scan of a library has yet to succeed. The first success closes the period for good. */
public enum FirstScanPeriod {
  OPEN,
  CLOSED
}
