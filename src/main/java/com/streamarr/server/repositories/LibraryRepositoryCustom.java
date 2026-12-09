package com.streamarr.server.repositories;

import com.streamarr.server.domain.Library;
import java.util.List;

public interface LibraryRepositoryCustom {

  /**
   * Serializes addLibrary in the caller's transaction, so a concurrent addLibrary reads the library
   * this one adds, then reads every library by name and id.
   *
   * @throws org.springframework.dao.PessimisticLockingFailureException past the bounded lock wait
   */
  List<Library> lockLibraryPathsForAddLibrary();
}
