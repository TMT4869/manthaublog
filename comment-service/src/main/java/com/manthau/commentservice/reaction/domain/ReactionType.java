package com.manthau.commentservice.reaction.domain;

import java.util.Set;

public enum ReactionType {
    like, bookmark, unicorn, fire, upvote, downvote;

    public static final Set<ReactionType> COMMENT_VOTES = Set.of(upvote, downvote);

    public boolean isCommentVote() {
        return COMMENT_VOTES.contains(this);
    }
}
