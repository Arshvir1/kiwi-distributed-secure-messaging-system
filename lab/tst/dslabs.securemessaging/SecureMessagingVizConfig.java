package dslabs.securemessaging;

import dslabs.framework.Address;
import dslabs.framework.Command;
import dslabs.framework.testing.StateGenerator;
import dslabs.framework.testing.StateGenerator.StateGeneratorBuilder;
import dslabs.framework.testing.Workload;
import dslabs.framework.testing.junit.Lab;
import dslabs.framework.testing.search.SearchState;
import dslabs.framework.testing.visualization.VizConfig;
import dslabs.framework.testing.LocalAddress;
import dslabs.securemessaging.MessagingApplication.Send;
import dslabs.securemessaging.MessagingApplication.SendOk;
import java.util.List;
import java.util.stream.Collectors;

import static dslabs.securemessaging.SecureMessagingTest.builder;
import static dslabs.securemessaging.SecureMessagingTest.directoryAddr;
import static dslabs.securemessaging.SecureMessagingTest.relay1Addr;
import static dslabs.securemessaging.SecureMessagingTest.relay2Addr;

@Lab("2")
public class SecureMessagingVizConfig extends VizConfig {

    @Override
    public SearchState getInitialState(int numServers, int numClients,
                                       List<List<String>> commands) {
        SearchState state =
                super.getInitialState(0, numClients, commands);
        state.addServer(directoryAddr);
        state.addServer(relay1Addr);
        state.addServer(relay2Addr);
        return state;
    }

    @Override
    protected StateGenerator stateGenerator(List<Address> servers,
                                            List<Address> clients,
                                            List<List<String>> workload) {
        StateGeneratorBuilder b = builder();

        if (workload != null && !workload.isEmpty()) {
            b.workloadSupplier(a -> {
                int idx = clients.indexOf(a);
                if (idx >= 0 && idx < workload.size()) {
                    List<Command> cmds = workload.get(idx).stream()
                            .map(s -> {
                                // Format: "recipientId:body"
                                String[] parts = s.split(":", 2);
                                return (Command) new Send(
                                        new LocalAddress(parts[0]),
                                        parts.length > 1 ? parts[1] : "");
                            })
                            .collect(Collectors.toList());
                    return Workload.workload(cmds);
                }
                return Workload.emptyWorkload();
            });
        }

        return b.build();
    }
}
