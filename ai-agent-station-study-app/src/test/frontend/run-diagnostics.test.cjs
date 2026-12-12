const test=require('node:test');
const assert=require('node:assert/strict');
const diag=require('../../main/resources/static/run-diagnostics.js');

test('old traces never imply an unavailable sandbox or a failed delivery',()=>{
  assert.equal(diag.overview([{kind:'MODEL',summary:{tools:2}}]),'');
  assert.match(diag.delivery(null),/没有.*记录/);
  assert.doesNotMatch(diag.delivery({status:'NO_RECORD'}),/失败|通过/);
});
test('wire observations take precedence over local reasons',()=>{
  const rows=diag.decision({toolNames:['run_python']},{finishReason:'stop'},{run_python:'DISABLED'});
  assert.match(JSON.stringify(rows),/模型未选择/);
  assert.doesNotMatch(JSON.stringify(rows),/沙箱未启用/);
  assert.match(JSON.stringify(diag.decision({},{},{run_python:'NOT_CONFIGURED'})),/沙箱连接配置不完整/);
});
test('delivery and review are independent; evaluation cannot report a saved file',()=>{
  assert.match(diag.delivery({review:'VERIFIED_FAIL',savedVersions:2}),/已保存 2.*未通过/);
  const text=diag.delivery({checksPassed:1,checksFailed:0});
  assert.match(text,/隔离评测/);
  assert.doesNotMatch(text,/已保存/);
});
test('distinguishes repeated results and model-only reasoning',()=>{
  const text=diag.overview([{kind:'MODEL',summary:{contentChars:0,reasoningChars:20}},
    ...['SAME_RESULT','CHANGED_RESULT'].map(repeat=>({kind:'TOOL',name:'abc',summary:{repeat}}))]);
  assert.match(text,/仅收到推理片段的请求 1 次/);
  assert.match(text,/相同 1 次，结果变化 1 次/);
});
