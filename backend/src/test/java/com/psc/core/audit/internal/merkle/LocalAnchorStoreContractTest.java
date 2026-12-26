package com.psc.core.audit.internal.merkle;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

class LocalAnchorStoreContractTest extends AnchorStoreContract {

  @TempDir Path dir;

  @Override
  AnchorStore open() throws IOException {
    return new LocalAnchorStore(dir);
  }
}
