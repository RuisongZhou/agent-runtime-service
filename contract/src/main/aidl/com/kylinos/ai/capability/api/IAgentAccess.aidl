package com.kylinos.ai.capability.api;

/**
 * For the app in which the user decides which agents may use which Services. The component and every
 * call need a signature permission of their own. Streams cannot reach this interface.
 *
 * Decisions answer "done", "gone" (the request or agent does not exist any more), "invalid" (nothing or
 * an unknown Service was selected), "full" (agent limit) or "failed" (not stored). A failed revocation is in effect anyway. The
 * Runtime keeps trying to store it, and the snapshot has "unsaved" set to true until then.
 */
interface IAgentAccess {
    /** JSON object with requests, agents and installed Services, see docs/reference/management-api.md. */
    String getSnapshot();
    /** The code is the one the user compared, so the decision cannot apply to a later request. */
    String allow(String requestId, String code, in String[] serviceIds);
    String deny(String requestId, String code);
    /** Replaces the Services of an agent. */
    String change(String agentId, in String[] serviceIds);
    String revoke(String agentId);
    String restore(String revokedId);
    String trust(String packageName, int uid, String certificate, in String[] serviceIds);
    String removeTrust(String agentId);
    String decideService(String revision, String action, String packageName, int uid, String certificate, in String[] agentIds);
    String editAgent(String revision, String action, String id, String code, int uid, String certificate, in String[] serviceIds);
    String snapshotPart(String token, int offset);
}
