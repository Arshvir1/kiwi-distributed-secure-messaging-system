package dslabs.securemessaging;

import dslabs.framework.Address;
import dslabs.framework.Node;
import java.util.HashMap;
import java.util.Map;
import lombok.EqualsAndHashCode;
import lombok.ToString;

/**
 * Directory service node (Section 3.2 — Directory Raft Group).
 *
 * Maintains the authoritative user → home-relay mapping.
 * In production this would be a Raft group (2f+1 replicas);
 * here it is a single node for dslabs testing simplicity.
 * DIR_LOOKUP and DIR_ASSIGN are handled as simple request/response.
 */
@ToString(callSuper = true)
@EqualsAndHashCode(callSuper = true)
public class DirectoryNode extends Node {
    /** user address → home relay address */
    private final Map<Address, Address> userToRelay;
    /** user address → epoch (monotonic fencing token) */
    private final Map<Address, Integer> userEpoch;
    private int nextEpoch;

    /**
     * @param address            this node's address
     * @param initialAssignments pre-populated user → relay mappings
     */
    public DirectoryNode(Address address,
                         Map<Address, Address> initialAssignments) {
        super(address);
        this.userToRelay = new HashMap<>(initialAssignments);
        this.userEpoch = new HashMap<>();
        this.nextEpoch = 1;
        for (Address userId : initialAssignments.keySet()) {
            userEpoch.put(userId, nextEpoch++);
        }
    }

    @Override
    public void init() {
        // Directory is passive — responds to lookup and assign requests.
    }

    /* ----- Message Handlers --------------------------------------------- */

    private void handleDirLookupRequest(DirLookupRequest m, Address sender) {
        Address homeRelay = userToRelay.get(m.recipientId());
        int epoch = userEpoch.getOrDefault(m.recipientId(), 0);
        send(new DirLookupResponse(m.recipientId(), homeRelay, epoch),
                sender);
    }

    private void handleDirAssignRequest(DirAssignRequest m, Address sender) {
        int epoch = nextEpoch++;
        userToRelay.put(m.userId(), m.relayId());
        userEpoch.put(m.userId(), epoch);
        send(new DirAssignResponse(
                m.userId(), m.relayId(), epoch, true), sender);
    }
}
