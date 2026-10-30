package com.yingju.security;

/**
 * [v274] 当前用户对某个项目的操作权限。顺序即强弱（ordinal 递增），用 {@link #atLeast} 比较。
 *
 * <p>为什么用枚举而不是一串 boolean：调高某个角色的能力时只需改映射表一处，
 * 不会出现「A 接口放行了、B 接口忘了放」的漏判。
 */
public enum ProjectPerm {

    /** 完全不可见（非 owner、非团队成员） */
    NONE,
    /** 可见 + 可导出/下载，但不可写（viewer / 只读） */
    VIEW,
    /** 可见 + 可审核（通过/驳回资产图、分镜），不可改文字、不可触发生成（reviewer / 审片） */
    REVIEW,
    /** 可见 + 可改剧本/分镜/资产，可触发生成（writer / 编剧） */
    EDIT,
    /** 可见 + 可删项目 + 可管理成员（owner / 平台 admin / 租户管理员） */
    MANAGE;

    public boolean atLeast(ProjectPerm need) {
        return this.ordinal() >= need.ordinal();
    }
}
