package com.tigercode.evcollector.privileged;

import android.os.Bundle;

interface IMapControlService {
    void destroy() = 16777114;
    Bundle forceStopMap() = 1;
    Bundle launchMap() = 2;
    Bundle wakePeerCollector() = 3;
    Bundle wakeOwnCollector() = 4;
}
