// 由 scripts.contracts.changelog 生成，仅含公开版本。
export const releases = [
  {
    "tag": "v2026.12.31",
    "date": "2026-12-31",
    "title": "MjSIP 语音中控 2026.12.31 · 9989 网页语音测试与 9988 业务剧本工作台",
    "commit": "80df9c72b839a887a4dd9fee74f5e872f9e56f6b",
    "categories": {
      "文档": 1,
      "新增": 1
    },
    "contributors": [
      "lovezhl456-sys"
    ],
    "highlights": {
      "feature": "浏览器可直拨 9989，9988 剧本工作台支持场景编辑、模拟、按键和版本切换。",
      "migration": "两条分机共用接听席位。启用剧本需要配置目录和分机绑定，普通分机仍按原路由工作。"
    }
  },
  {
    "tag": "v2026.12.30.1",
    "date": "2026-12-30",
    "title": "MjSIP 语音中控 2026.12.30.1 · 并行调用链与通话时序",
    "commit": "c5c5d026274c0c6ad918b5ae639c07df01f8c0c4",
    "categories": {
      "发布": 1
    },
    "contributors": [
      "lovezhl456-sys"
    ],
    "highlights": {
      "feature": "架构导览增加并行调用链、通话时序、媒体连接和诊断证据视图。",
      "migration": "站点新增脚本和样式，更新时一起替换对应的静态资源。"
    }
  },
  {
    "tag": "v2026.12.30",
    "date": "2026-12-30",
    "title": "MjSIP 语音中控 2026.12.30",
    "commit": "f5de5c217ba296070a47eef3af7d2225344bfa28",
    "categories": {
      "发布": 1
    },
    "contributors": [
      "lovezhl456-sys"
    ],
    "highlights": {
      "feature": "首版提供 SIP/UDP 来电、PCMU 和 PCMA 音频、事件型按键与语音后端接入。",
      "migration": "使用对应标签的构建说明。浏览器直连与本机坐席需要单独启用。"
    }
  }
]
