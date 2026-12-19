package com.manthau.postservice.admin.approve;

/** version: the post version the admin read (GET /api/admin/posts/{id} or the pending list). */
public record ApprovePostRequest(Long version) {}
