package c1sample;

import checker.CheckerCatalog;
import checker.CheckerExtension;
import checker.ProcessIsolationPolicy;

import java.util.List;

/** ServiceLoader registration of the C1 sample tool under two process-isolation policies. */
public class C1SampleExtension implements CheckerExtension {
    @Override
    public List<CheckerCatalog.Registration> registrations() {
        var module = C1SampleAdapter.module();
        return List.of(
                C1SampleAdapter.registration(C1SampleAdapter.SELECTION_ON_TIMEOUT, ProcessIsolationPolicy.ON_TIMEOUT, module),
                C1SampleAdapter.registration(C1SampleAdapter.SELECTION_ALWAYS, ProcessIsolationPolicy.ALWAYS, module));
    }
}
