package com.manthau.postservice.admin.checks;

import java.util.List;

/**
 * One automated check shown to the reviewer.
 *
 * @param status  PASS: fine; WARN: look at it before deciding; FAIL: breaks a rule
 * @param details what triggered the check (links, duplicate posts), empty when it passed
 */
public record ReviewCheck(String code, Status status, String message, List<String> details) {

    public enum Status { PASS, WARN, FAIL }

    static ReviewCheck pass(String code, String message) {
        return new ReviewCheck(code, Status.PASS, message, List.of());
    }
}
