/* Render recorded facts only. No inferences from model prose. */
const TAgentDiagnostics = (() => {
  'use strict';
  const reviews = {VERIFIED_PASS:'通过', VERIFIED_FAIL:'未通过', VERIFIED_OPTIMIZE:'可交付，有改进建议', QUALITY_NOT_VERIFIED:'未取得有效裁决'};
  function delivery(d) {
    if (!d) return '没有交付和评审记录';
    const facts = [];
    if (d.savedVersions > 0) facts.push('已保存 ' + d.savedVersions + ' 个产物版本');
    if (d.unsavedAttempts > 0) facts.push('未保存或跳过 ' + d.unsavedAttempts + ' 次');
    if (d.checksPassed || d.checksFailed)
      facts.push('隔离评测，未保存到个人空间', '格式或文件读取检查通过 ' + d.checksPassed + ' 次，未通过 ' + d.checksFailed + ' 次');
    if (!facts.length) facts.push('未记录文件交付');
    facts.push('最近一次 Auto 评审 ' + (reviews[d.review] || '无记录'));
    return facts.join(' · ');
  }
  const reasons = {
    STAGE:'当前阶段不允许', DISABLED:'沙箱未启用', NOT_CONFIGURED:'沙箱连接配置不完整',
    NODE_DISABLED:'节点已关闭代码执行', NO_SERVICE:'未装配服务', UNAVAILABLE:'服务不可用',
    NO_READABLE_INPUT:'没有可读取的附件或读取服务不可用', RECOVERY_LIMIT:'已达到产物修复上限',
    NO_CALLBACK:'本次没有可用的业务工具回调'
  };
  function decision(request, reply, policy) {
    const sent = new Set(request.toolNames || []);
    const chosen = new Set((reply.toolCalls || []).map(c=>c.function?.name).filter(Boolean));
    const rows = [['实际发送的工具', [...sent].join('、') || '无']];
    if (policy?.profile) rows.push(['工具策略', policy.profile === 'FORCED_OFF' ? '本次请求强制禁用工具' : policy.profile]);
    for (const key of ['run_python','create_artifact','read_attachment','business']) {
      if (sent.has(key)) rows.push([key, chosen.has(key) ? '模型已请求调用，执行结果见工具记录'
        : reply.finishReason ? '已发送，模型未选择' : '已发送，未观察到调用']);
      else if (policy?.[key]) rows.push([key === 'business' ? '业务工具' : key, '未发送，' + (reasons[policy[key]] || '原因未知')]);
    }
    return rows;
  }
  function timings(marks, reply) {
    const rows = [];
    for (const [key,label] of [['firstReasoningMs','首次推理片段'],['firstContentMs','首次正文'],['firstToolMs','首次工具调用片段']])
      if (Number.isFinite(marks?.[key])) rows.push([label, (marks[key] / 1000).toFixed(1) + ' 秒']);
    if (Number.isFinite(reply.reasoningChars)) rows.push(['模型返回', '推理 ' + reply.reasoningChars + ' 字符，正文 ' + reply.contentChars + ' 字符']);
    return rows;
  }
  function overview(nodes) {
    let reasoningOnly=0, same=0, changed=0;
    const tools = new Map();
    function counts(name) {
      if (!tools.has(name)) tools.set(name,{sent:0,chosen:0,ran:0,errors:0});
      return tools.get(name);
    }
    const observed=nodes.some(n=>n.kind==='MODEL' && (n.summary?.toolDecision || n.summary?.toolNames));
    for (const n of nodes) {
      const s=n.summary||{};
      if (n.kind==='TOOL') {
        if (s.repeat==='SAME_RESULT') same++;
        if (s.repeat==='CHANGED_RESULT') changed++;
        const metric=counts(n.name);
        metric.ran++;
        if (['error','failed','ERROR','FAILED'].includes(n.status)) metric.errors++;
      } else if (n.kind==='MODEL') {
        if (s.reasoningChars>0 && s.contentChars===0 && !s.toolCalls?.length) reasoningOnly++;
        for (const name of new Set(s.toolNames || [])) counts(name).sent++;
        for (const name of s.toolCalls || []) counts(name).chosen++;
      }
    }
    const facts=[];
    if (observed) for (const [name,metric] of tools) {
      if (!metric.chosen && !metric.ran) continue;
      facts.push(name+' 在 '+metric.sent+' 次请求中提供，模型请求调用 '+metric.chosen+' 次，记录执行 '+metric.ran+' 次，其中失败 '+metric.errors+' 次');
      if (facts.length===6) { facts.push('更多工具见下方记录');break; }
    }
    if (reasoningOnly) facts.push('仅收到推理片段的请求 '+reasoningOnly+' 次');
    if (same || changed) facts.push('同一步同参数重复调用，结果相同 '+same+' 次，结果变化 '+changed+' 次');
    return facts.join('。');
  }
  return {delivery,decision,timings,overview};
})();
if (typeof module !== 'undefined' && module.exports) module.exports=TAgentDiagnostics;
