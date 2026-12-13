# Seedance 参考生视频：预览请求模板

杭州 AI Store 继承默认配置时，参考生视频（`r2v`）使用 `cdance2.5`，一般只需给出 `mode`、`prompt` 和 `references`，无需手写模板。高级设置或按次 `request_template` 可将模板 `body` 的顶层 `content` 值写为 `"$seedance_reference_content"`。

这是 AndroidAIHarness 在本地展开的**模板占位符**，不是供应商字段值，不要放在 `prompt` 或直接发送的完整 `body` 里。展开结果是 Seedance 的 `content` 数组：先是 `{"type":"text","text":"…"}`，接着按输入顺序写入 `image_url`、`video_url` 或 `audio_url`。每个素材保留 `role`，分别来自 `references[].type` 的 `reference_image`、`reference_video` 或 `reference_audio`。素材必须是供应商可读取的 HTTPS 直链；不使用本地文件、Base64 或 `images` 字段。

下例传给 `media_request_preview`；只预览，不提交、不计费。替换示例素材地址，并在已保存的服务上核对模型、路径和字段。如随后提出生成请求，同一轮用相同参数调用 `media_generate`，并遵循审批。

```json
{
  "mode": "r2v",
  "model": "cdance2.5",
  "prompt": "小猫拨动毛线球",
  "references": [
    {"type": "reference_image", "url": "https://media.example.invalid/cat.jpg"}
  ],
  "parameters": {"duration": 5, "resolution": "480p", "ratio": "16:9", "generate_audio": false, "watermark": false},
  "request_template": {
    "submit_path": "/v1/contents/generations/tasks",
    "body": {"model": "$model", "content": "$seedance_reference_content"},
    "parameters_at_root": true,
    "async": true,
    "task_path": "/v1/contents/generations/tasks/{task_id}",
    "task_id_path": "id",
    "status_path": "status",
    "result_paths": ["content.video_url", "content.video_urls", "output.video_url"]
  }
}
```

异步查询使用 `/v1/contents/generations/tasks/{task_id}`。不要写入凭据或启用千问专用 `dashscope_async`。
