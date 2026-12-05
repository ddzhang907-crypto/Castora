// @ts-nocheck
// Generated from schema.ts; npm run schema. No runtime eval (strict browser CSP).
"use strict";
export const validate = validate10;
const schema11 = {"$schema":"http://json-schema.org/draft-07/schema#","oneOf":[{"type":"object","additionalProperties":false,"required":["version","type","requestId","name","busy"],"properties":{"version":{"const":1},"type":{"const":"register"},"requestId":{"type":"string","minLength":1,"maxLength":64},"name":{"type":"string","minLength":1,"maxLength":64},"busy":{"type":"boolean"}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","receiverId","token","code","expiresAt"],"properties":{"version":{"const":1},"type":{"const":"registered"},"requestId":{"type":"string","minLength":1,"maxLength":64},"receiverId":{"type":"string","minLength":1,"maxLength":128},"token":{"type":"string","minLength":1,"maxLength":128},"code":{"type":["string","null"],"pattern":"^\\d{8}$"},"expiresAt":{"type":["integer","null"],"minimum":0}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","token","busy"],"properties":{"version":{"const":1},"type":{"const":"availability"},"requestId":{"type":"string","minLength":1,"maxLength":64},"token":{"type":"string","minLength":1,"maxLength":128},"busy":{"type":"boolean"}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","code"],"properties":{"version":{"const":1},"type":{"const":"pair"},"requestId":{"type":"string","minLength":1,"maxLength":64},"code":{"type":"string","pattern":"^\\d{8}$"}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation"],"properties":{"version":{"const":1},"type":{"const":"pair-request"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation","token"],"properties":{"version":{"const":1},"type":{"const":"accept"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647},"token":{"type":"string","minLength":1,"maxLength":128}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation","token","reason"],"properties":{"version":{"const":1},"type":{"const":"reject"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647},"token":{"type":"string","minLength":1,"maxLength":128},"reason":{"enum":["INVALID_MESSAGE","UNSUPPORTED_VERSION","EXPIRED_CODE","BUSY","UNAUTHORIZED","STALE_SESSION","INVALID_STATE","RATE_LIMITED","SIGNAL_OVERFLOW","UNSUPPORTED_MEDIA","TIMEOUT"]}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation","token"],"properties":{"version":{"const":1},"type":{"const":"paired"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647},"token":{"type":"string","minLength":1,"maxLength":128}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation","token","sdp"],"properties":{"version":{"const":1},"type":{"const":"offer"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647},"token":{"type":"string","minLength":1,"maxLength":128},"sdp":{"type":"string","minLength":1,"maxLength":49152}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation","token","sdp"],"properties":{"version":{"const":1},"type":{"const":"answer"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647},"token":{"type":"string","minLength":1,"maxLength":128},"sdp":{"type":"string","minLength":1,"maxLength":49152}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation","token","candidate","sdpMid","sdpMLineIndex"],"properties":{"version":{"const":1},"type":{"const":"ice"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647},"token":{"type":"string","minLength":1,"maxLength":128},"candidate":{"type":["string","null"],"maxLength":2048},"sdpMid":{"type":["string","null"],"maxLength":64},"sdpMLineIndex":{"type":["integer","null"],"minimum":0,"maximum":8}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation","token","state"],"properties":{"version":{"const":1},"type":{"const":"status"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647},"token":{"type":"string","minLength":1,"maxLength":128},"state":{"enum":["connecting","playing"]}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation","token","reason"],"properties":{"version":{"const":1},"type":{"const":"end"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647},"token":{"type":"string","minLength":1,"maxLength":128},"reason":{"type":"string","minLength":1,"maxLength":128}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","sessionId","generation"],"properties":{"version":{"const":1},"type":{"const":"signal-offline"},"requestId":{"type":"string","minLength":1,"maxLength":64},"sessionId":{"type":"string","minLength":1,"maxLength":128},"generation":{"type":"integer","minimum":1,"maximum":2147483647}}},{"type":"object","additionalProperties":false,"required":["version","type","requestId","code"],"properties":{"version":{"const":1},"type":{"const":"error"},"requestId":{"type":"string","minLength":1,"maxLength":64},"code":{"enum":["INVALID_MESSAGE","UNSUPPORTED_VERSION","EXPIRED_CODE","BUSY","UNAUTHORIZED","STALE_SESSION","INVALID_STATE","RATE_LIMITED","SIGNAL_OVERFLOW","UNSUPPORTED_MEDIA","TIMEOUT"]}}}]};
const pattern0 = new RegExp("^\\d{8}$", "u");
const func2 = Object.prototype.hasOwnProperty;

function validate10(data, {instancePath="", parentData, parentDataProperty, rootData=data}={}){
let vErrors = null;
let errors = 0;
const _errs0 = errors;
let valid0 = false;
let passing0 = null;
const _errs1 = errors;
if(errors === _errs1){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing0;
if((((((data.version === undefined) && (missing0 = "version")) || ((data.type === undefined) && (missing0 = "type"))) || ((data.requestId === undefined) && (missing0 = "requestId"))) || ((data.name === undefined) && (missing0 = "name"))) || ((data.busy === undefined) && (missing0 = "busy"))){
const err0 = {instancePath,schemaPath:"#/oneOf/0/required",keyword:"required",params:{missingProperty: missing0},message:"must have required property '"+missing0+"'"};
if(vErrors === null){
vErrors = [err0];
}
else {
vErrors.push(err0);
}
errors++;
}
else {
const _errs3 = errors;
for(const key0 in data){
if(!(((((key0 === "version") || (key0 === "type")) || (key0 === "requestId")) || (key0 === "name")) || (key0 === "busy"))){
const err1 = {instancePath,schemaPath:"#/oneOf/0/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key0},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err1];
}
else {
vErrors.push(err1);
}
errors++;
break;
}
}
if(_errs3 === errors){
if(data.version !== undefined){
const _errs4 = errors;
if(1 !== data.version){
const err2 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/0/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err2];
}
else {
vErrors.push(err2);
}
errors++;
}
var valid1 = _errs4 === errors;
}
else {
var valid1 = true;
}
if(valid1){
if(data.type !== undefined){
const _errs5 = errors;
if("register" !== data.type){
const err3 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/0/properties/type/const",keyword:"const",params:{allowedValue: "register"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err3];
}
else {
vErrors.push(err3);
}
errors++;
}
var valid1 = _errs5 === errors;
}
else {
var valid1 = true;
}
if(valid1){
if(data.requestId !== undefined){
let data2 = data.requestId;
const _errs6 = errors;
if(errors === _errs6){
if(typeof data2 === "string"){
if(data2.length > 64){
const err4 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/0/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err4];
}
else {
vErrors.push(err4);
}
errors++;
}
else {
if(data2.length < 1){
const err5 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/0/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err5];
}
else {
vErrors.push(err5);
}
errors++;
}
}
}
else {
const err6 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/0/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err6];
}
else {
vErrors.push(err6);
}
errors++;
}
}
var valid1 = _errs6 === errors;
}
else {
var valid1 = true;
}
if(valid1){
if(data.name !== undefined){
let data3 = data.name;
const _errs8 = errors;
if(errors === _errs8){
if(typeof data3 === "string"){
if(data3.length > 64){
const err7 = {instancePath:instancePath+"/name",schemaPath:"#/oneOf/0/properties/name/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err7];
}
else {
vErrors.push(err7);
}
errors++;
}
else {
if(data3.length < 1){
const err8 = {instancePath:instancePath+"/name",schemaPath:"#/oneOf/0/properties/name/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err8];
}
else {
vErrors.push(err8);
}
errors++;
}
}
}
else {
const err9 = {instancePath:instancePath+"/name",schemaPath:"#/oneOf/0/properties/name/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err9];
}
else {
vErrors.push(err9);
}
errors++;
}
}
var valid1 = _errs8 === errors;
}
else {
var valid1 = true;
}
if(valid1){
if(data.busy !== undefined){
const _errs10 = errors;
if(typeof data.busy !== "boolean"){
const err10 = {instancePath:instancePath+"/busy",schemaPath:"#/oneOf/0/properties/busy/type",keyword:"type",params:{type: "boolean"},message:"must be boolean"};
if(vErrors === null){
vErrors = [err10];
}
else {
vErrors.push(err10);
}
errors++;
}
var valid1 = _errs10 === errors;
}
else {
var valid1 = true;
}
}
}
}
}
}
}
}
else {
const err11 = {instancePath,schemaPath:"#/oneOf/0/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err11];
}
else {
vErrors.push(err11);
}
errors++;
}
}
var _valid0 = _errs1 === errors;
if(_valid0){
valid0 = true;
passing0 = 0;
}
const _errs12 = errors;
if(errors === _errs12){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing1;
if((((((((data.version === undefined) && (missing1 = "version")) || ((data.type === undefined) && (missing1 = "type"))) || ((data.requestId === undefined) && (missing1 = "requestId"))) || ((data.receiverId === undefined) && (missing1 = "receiverId"))) || ((data.token === undefined) && (missing1 = "token"))) || ((data.code === undefined) && (missing1 = "code"))) || ((data.expiresAt === undefined) && (missing1 = "expiresAt"))){
const err12 = {instancePath,schemaPath:"#/oneOf/1/required",keyword:"required",params:{missingProperty: missing1},message:"must have required property '"+missing1+"'"};
if(vErrors === null){
vErrors = [err12];
}
else {
vErrors.push(err12);
}
errors++;
}
else {
const _errs14 = errors;
for(const key1 in data){
if(!(((((((key1 === "version") || (key1 === "type")) || (key1 === "requestId")) || (key1 === "receiverId")) || (key1 === "token")) || (key1 === "code")) || (key1 === "expiresAt"))){
const err13 = {instancePath,schemaPath:"#/oneOf/1/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key1},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err13];
}
else {
vErrors.push(err13);
}
errors++;
break;
}
}
if(_errs14 === errors){
if(data.version !== undefined){
const _errs15 = errors;
if(1 !== data.version){
const err14 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/1/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err14];
}
else {
vErrors.push(err14);
}
errors++;
}
var valid2 = _errs15 === errors;
}
else {
var valid2 = true;
}
if(valid2){
if(data.type !== undefined){
const _errs16 = errors;
if("registered" !== data.type){
const err15 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/1/properties/type/const",keyword:"const",params:{allowedValue: "registered"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err15];
}
else {
vErrors.push(err15);
}
errors++;
}
var valid2 = _errs16 === errors;
}
else {
var valid2 = true;
}
if(valid2){
if(data.requestId !== undefined){
let data7 = data.requestId;
const _errs17 = errors;
if(errors === _errs17){
if(typeof data7 === "string"){
if(data7.length > 64){
const err16 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/1/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err16];
}
else {
vErrors.push(err16);
}
errors++;
}
else {
if(data7.length < 1){
const err17 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/1/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err17];
}
else {
vErrors.push(err17);
}
errors++;
}
}
}
else {
const err18 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/1/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err18];
}
else {
vErrors.push(err18);
}
errors++;
}
}
var valid2 = _errs17 === errors;
}
else {
var valid2 = true;
}
if(valid2){
if(data.receiverId !== undefined){
let data8 = data.receiverId;
const _errs19 = errors;
if(errors === _errs19){
if(typeof data8 === "string"){
if(data8.length > 128){
const err19 = {instancePath:instancePath+"/receiverId",schemaPath:"#/oneOf/1/properties/receiverId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err19];
}
else {
vErrors.push(err19);
}
errors++;
}
else {
if(data8.length < 1){
const err20 = {instancePath:instancePath+"/receiverId",schemaPath:"#/oneOf/1/properties/receiverId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err20];
}
else {
vErrors.push(err20);
}
errors++;
}
}
}
else {
const err21 = {instancePath:instancePath+"/receiverId",schemaPath:"#/oneOf/1/properties/receiverId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err21];
}
else {
vErrors.push(err21);
}
errors++;
}
}
var valid2 = _errs19 === errors;
}
else {
var valid2 = true;
}
if(valid2){
if(data.token !== undefined){
let data9 = data.token;
const _errs21 = errors;
if(errors === _errs21){
if(typeof data9 === "string"){
if(data9.length > 128){
const err22 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/1/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err22];
}
else {
vErrors.push(err22);
}
errors++;
}
else {
if(data9.length < 1){
const err23 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/1/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err23];
}
else {
vErrors.push(err23);
}
errors++;
}
}
}
else {
const err24 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/1/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err24];
}
else {
vErrors.push(err24);
}
errors++;
}
}
var valid2 = _errs21 === errors;
}
else {
var valid2 = true;
}
if(valid2){
if(data.code !== undefined){
let data10 = data.code;
const _errs23 = errors;
if((typeof data10 !== "string") && (data10 !== null)){
const err25 = {instancePath:instancePath+"/code",schemaPath:"#/oneOf/1/properties/code/type",keyword:"type",params:{type: schema11.oneOf[1].properties.code.type},message:"must be string,null"};
if(vErrors === null){
vErrors = [err25];
}
else {
vErrors.push(err25);
}
errors++;
}
if(errors === _errs23){
if(typeof data10 === "string"){
if(!pattern0.test(data10)){
const err26 = {instancePath:instancePath+"/code",schemaPath:"#/oneOf/1/properties/code/pattern",keyword:"pattern",params:{pattern: "^\\d{8}$"},message:"must match pattern \""+"^\\d{8}$"+"\""};
if(vErrors === null){
vErrors = [err26];
}
else {
vErrors.push(err26);
}
errors++;
}
}
}
var valid2 = _errs23 === errors;
}
else {
var valid2 = true;
}
if(valid2){
if(data.expiresAt !== undefined){
let data11 = data.expiresAt;
const _errs25 = errors;
if((!(((typeof data11 == "number") && (!(data11 % 1) && !isNaN(data11))) && (isFinite(data11)))) && (data11 !== null)){
const err27 = {instancePath:instancePath+"/expiresAt",schemaPath:"#/oneOf/1/properties/expiresAt/type",keyword:"type",params:{type: schema11.oneOf[1].properties.expiresAt.type},message:"must be integer,null"};
if(vErrors === null){
vErrors = [err27];
}
else {
vErrors.push(err27);
}
errors++;
}
if(errors === _errs25){
if((typeof data11 == "number") && (isFinite(data11))){
if(data11 < 0 || isNaN(data11)){
const err28 = {instancePath:instancePath+"/expiresAt",schemaPath:"#/oneOf/1/properties/expiresAt/minimum",keyword:"minimum",params:{comparison: ">=", limit: 0},message:"must be >= 0"};
if(vErrors === null){
vErrors = [err28];
}
else {
vErrors.push(err28);
}
errors++;
}
}
}
var valid2 = _errs25 === errors;
}
else {
var valid2 = true;
}
}
}
}
}
}
}
}
}
}
else {
const err29 = {instancePath,schemaPath:"#/oneOf/1/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err29];
}
else {
vErrors.push(err29);
}
errors++;
}
}
var _valid0 = _errs12 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 1];
}
else {
if(_valid0){
valid0 = true;
passing0 = 1;
}
const _errs27 = errors;
if(errors === _errs27){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing2;
if((((((data.version === undefined) && (missing2 = "version")) || ((data.type === undefined) && (missing2 = "type"))) || ((data.requestId === undefined) && (missing2 = "requestId"))) || ((data.token === undefined) && (missing2 = "token"))) || ((data.busy === undefined) && (missing2 = "busy"))){
const err30 = {instancePath,schemaPath:"#/oneOf/2/required",keyword:"required",params:{missingProperty: missing2},message:"must have required property '"+missing2+"'"};
if(vErrors === null){
vErrors = [err30];
}
else {
vErrors.push(err30);
}
errors++;
}
else {
const _errs29 = errors;
for(const key2 in data){
if(!(((((key2 === "version") || (key2 === "type")) || (key2 === "requestId")) || (key2 === "token")) || (key2 === "busy"))){
const err31 = {instancePath,schemaPath:"#/oneOf/2/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key2},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err31];
}
else {
vErrors.push(err31);
}
errors++;
break;
}
}
if(_errs29 === errors){
if(data.version !== undefined){
const _errs30 = errors;
if(1 !== data.version){
const err32 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/2/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err32];
}
else {
vErrors.push(err32);
}
errors++;
}
var valid3 = _errs30 === errors;
}
else {
var valid3 = true;
}
if(valid3){
if(data.type !== undefined){
const _errs31 = errors;
if("availability" !== data.type){
const err33 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/2/properties/type/const",keyword:"const",params:{allowedValue: "availability"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err33];
}
else {
vErrors.push(err33);
}
errors++;
}
var valid3 = _errs31 === errors;
}
else {
var valid3 = true;
}
if(valid3){
if(data.requestId !== undefined){
let data14 = data.requestId;
const _errs32 = errors;
if(errors === _errs32){
if(typeof data14 === "string"){
if(data14.length > 64){
const err34 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/2/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err34];
}
else {
vErrors.push(err34);
}
errors++;
}
else {
if(data14.length < 1){
const err35 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/2/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err35];
}
else {
vErrors.push(err35);
}
errors++;
}
}
}
else {
const err36 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/2/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err36];
}
else {
vErrors.push(err36);
}
errors++;
}
}
var valid3 = _errs32 === errors;
}
else {
var valid3 = true;
}
if(valid3){
if(data.token !== undefined){
let data15 = data.token;
const _errs34 = errors;
if(errors === _errs34){
if(typeof data15 === "string"){
if(data15.length > 128){
const err37 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/2/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err37];
}
else {
vErrors.push(err37);
}
errors++;
}
else {
if(data15.length < 1){
const err38 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/2/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err38];
}
else {
vErrors.push(err38);
}
errors++;
}
}
}
else {
const err39 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/2/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err39];
}
else {
vErrors.push(err39);
}
errors++;
}
}
var valid3 = _errs34 === errors;
}
else {
var valid3 = true;
}
if(valid3){
if(data.busy !== undefined){
const _errs36 = errors;
if(typeof data.busy !== "boolean"){
const err40 = {instancePath:instancePath+"/busy",schemaPath:"#/oneOf/2/properties/busy/type",keyword:"type",params:{type: "boolean"},message:"must be boolean"};
if(vErrors === null){
vErrors = [err40];
}
else {
vErrors.push(err40);
}
errors++;
}
var valid3 = _errs36 === errors;
}
else {
var valid3 = true;
}
}
}
}
}
}
}
}
else {
const err41 = {instancePath,schemaPath:"#/oneOf/2/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err41];
}
else {
vErrors.push(err41);
}
errors++;
}
}
var _valid0 = _errs27 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 2];
}
else {
if(_valid0){
valid0 = true;
passing0 = 2;
}
const _errs38 = errors;
if(errors === _errs38){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing3;
if(((((data.version === undefined) && (missing3 = "version")) || ((data.type === undefined) && (missing3 = "type"))) || ((data.requestId === undefined) && (missing3 = "requestId"))) || ((data.code === undefined) && (missing3 = "code"))){
const err42 = {instancePath,schemaPath:"#/oneOf/3/required",keyword:"required",params:{missingProperty: missing3},message:"must have required property '"+missing3+"'"};
if(vErrors === null){
vErrors = [err42];
}
else {
vErrors.push(err42);
}
errors++;
}
else {
const _errs40 = errors;
for(const key3 in data){
if(!((((key3 === "version") || (key3 === "type")) || (key3 === "requestId")) || (key3 === "code"))){
const err43 = {instancePath,schemaPath:"#/oneOf/3/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key3},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err43];
}
else {
vErrors.push(err43);
}
errors++;
break;
}
}
if(_errs40 === errors){
if(data.version !== undefined){
const _errs41 = errors;
if(1 !== data.version){
const err44 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/3/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err44];
}
else {
vErrors.push(err44);
}
errors++;
}
var valid4 = _errs41 === errors;
}
else {
var valid4 = true;
}
if(valid4){
if(data.type !== undefined){
const _errs42 = errors;
if("pair" !== data.type){
const err45 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/3/properties/type/const",keyword:"const",params:{allowedValue: "pair"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err45];
}
else {
vErrors.push(err45);
}
errors++;
}
var valid4 = _errs42 === errors;
}
else {
var valid4 = true;
}
if(valid4){
if(data.requestId !== undefined){
let data19 = data.requestId;
const _errs43 = errors;
if(errors === _errs43){
if(typeof data19 === "string"){
if(data19.length > 64){
const err46 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/3/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err46];
}
else {
vErrors.push(err46);
}
errors++;
}
else {
if(data19.length < 1){
const err47 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/3/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err47];
}
else {
vErrors.push(err47);
}
errors++;
}
}
}
else {
const err48 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/3/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err48];
}
else {
vErrors.push(err48);
}
errors++;
}
}
var valid4 = _errs43 === errors;
}
else {
var valid4 = true;
}
if(valid4){
if(data.code !== undefined){
let data20 = data.code;
const _errs45 = errors;
if(errors === _errs45){
if(typeof data20 === "string"){
if(!pattern0.test(data20)){
const err49 = {instancePath:instancePath+"/code",schemaPath:"#/oneOf/3/properties/code/pattern",keyword:"pattern",params:{pattern: "^\\d{8}$"},message:"must match pattern \""+"^\\d{8}$"+"\""};
if(vErrors === null){
vErrors = [err49];
}
else {
vErrors.push(err49);
}
errors++;
}
}
else {
const err50 = {instancePath:instancePath+"/code",schemaPath:"#/oneOf/3/properties/code/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err50];
}
else {
vErrors.push(err50);
}
errors++;
}
}
var valid4 = _errs45 === errors;
}
else {
var valid4 = true;
}
}
}
}
}
}
}
else {
const err51 = {instancePath,schemaPath:"#/oneOf/3/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err51];
}
else {
vErrors.push(err51);
}
errors++;
}
}
var _valid0 = _errs38 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 3];
}
else {
if(_valid0){
valid0 = true;
passing0 = 3;
}
const _errs47 = errors;
if(errors === _errs47){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing4;
if((((((data.version === undefined) && (missing4 = "version")) || ((data.type === undefined) && (missing4 = "type"))) || ((data.requestId === undefined) && (missing4 = "requestId"))) || ((data.sessionId === undefined) && (missing4 = "sessionId"))) || ((data.generation === undefined) && (missing4 = "generation"))){
const err52 = {instancePath,schemaPath:"#/oneOf/4/required",keyword:"required",params:{missingProperty: missing4},message:"must have required property '"+missing4+"'"};
if(vErrors === null){
vErrors = [err52];
}
else {
vErrors.push(err52);
}
errors++;
}
else {
const _errs49 = errors;
for(const key4 in data){
if(!(((((key4 === "version") || (key4 === "type")) || (key4 === "requestId")) || (key4 === "sessionId")) || (key4 === "generation"))){
const err53 = {instancePath,schemaPath:"#/oneOf/4/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key4},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err53];
}
else {
vErrors.push(err53);
}
errors++;
break;
}
}
if(_errs49 === errors){
if(data.version !== undefined){
const _errs50 = errors;
if(1 !== data.version){
const err54 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/4/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err54];
}
else {
vErrors.push(err54);
}
errors++;
}
var valid5 = _errs50 === errors;
}
else {
var valid5 = true;
}
if(valid5){
if(data.type !== undefined){
const _errs51 = errors;
if("pair-request" !== data.type){
const err55 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/4/properties/type/const",keyword:"const",params:{allowedValue: "pair-request"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err55];
}
else {
vErrors.push(err55);
}
errors++;
}
var valid5 = _errs51 === errors;
}
else {
var valid5 = true;
}
if(valid5){
if(data.requestId !== undefined){
let data23 = data.requestId;
const _errs52 = errors;
if(errors === _errs52){
if(typeof data23 === "string"){
if(data23.length > 64){
const err56 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/4/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err56];
}
else {
vErrors.push(err56);
}
errors++;
}
else {
if(data23.length < 1){
const err57 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/4/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err57];
}
else {
vErrors.push(err57);
}
errors++;
}
}
}
else {
const err58 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/4/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err58];
}
else {
vErrors.push(err58);
}
errors++;
}
}
var valid5 = _errs52 === errors;
}
else {
var valid5 = true;
}
if(valid5){
if(data.sessionId !== undefined){
let data24 = data.sessionId;
const _errs54 = errors;
if(errors === _errs54){
if(typeof data24 === "string"){
if(data24.length > 128){
const err59 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/4/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err59];
}
else {
vErrors.push(err59);
}
errors++;
}
else {
if(data24.length < 1){
const err60 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/4/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err60];
}
else {
vErrors.push(err60);
}
errors++;
}
}
}
else {
const err61 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/4/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err61];
}
else {
vErrors.push(err61);
}
errors++;
}
}
var valid5 = _errs54 === errors;
}
else {
var valid5 = true;
}
if(valid5){
if(data.generation !== undefined){
let data25 = data.generation;
const _errs56 = errors;
if(!(((typeof data25 == "number") && (!(data25 % 1) && !isNaN(data25))) && (isFinite(data25)))){
const err62 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/4/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err62];
}
else {
vErrors.push(err62);
}
errors++;
}
if(errors === _errs56){
if((typeof data25 == "number") && (isFinite(data25))){
if(data25 > 2147483647 || isNaN(data25)){
const err63 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/4/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err63];
}
else {
vErrors.push(err63);
}
errors++;
}
else {
if(data25 < 1 || isNaN(data25)){
const err64 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/4/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err64];
}
else {
vErrors.push(err64);
}
errors++;
}
}
}
}
var valid5 = _errs56 === errors;
}
else {
var valid5 = true;
}
}
}
}
}
}
}
}
else {
const err65 = {instancePath,schemaPath:"#/oneOf/4/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err65];
}
else {
vErrors.push(err65);
}
errors++;
}
}
var _valid0 = _errs47 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 4];
}
else {
if(_valid0){
valid0 = true;
passing0 = 4;
}
const _errs58 = errors;
if(errors === _errs58){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing5;
if(((((((data.version === undefined) && (missing5 = "version")) || ((data.type === undefined) && (missing5 = "type"))) || ((data.requestId === undefined) && (missing5 = "requestId"))) || ((data.sessionId === undefined) && (missing5 = "sessionId"))) || ((data.generation === undefined) && (missing5 = "generation"))) || ((data.token === undefined) && (missing5 = "token"))){
const err66 = {instancePath,schemaPath:"#/oneOf/5/required",keyword:"required",params:{missingProperty: missing5},message:"must have required property '"+missing5+"'"};
if(vErrors === null){
vErrors = [err66];
}
else {
vErrors.push(err66);
}
errors++;
}
else {
const _errs60 = errors;
for(const key5 in data){
if(!((((((key5 === "version") || (key5 === "type")) || (key5 === "requestId")) || (key5 === "sessionId")) || (key5 === "generation")) || (key5 === "token"))){
const err67 = {instancePath,schemaPath:"#/oneOf/5/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key5},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err67];
}
else {
vErrors.push(err67);
}
errors++;
break;
}
}
if(_errs60 === errors){
if(data.version !== undefined){
const _errs61 = errors;
if(1 !== data.version){
const err68 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/5/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err68];
}
else {
vErrors.push(err68);
}
errors++;
}
var valid6 = _errs61 === errors;
}
else {
var valid6 = true;
}
if(valid6){
if(data.type !== undefined){
const _errs62 = errors;
if("accept" !== data.type){
const err69 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/5/properties/type/const",keyword:"const",params:{allowedValue: "accept"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err69];
}
else {
vErrors.push(err69);
}
errors++;
}
var valid6 = _errs62 === errors;
}
else {
var valid6 = true;
}
if(valid6){
if(data.requestId !== undefined){
let data28 = data.requestId;
const _errs63 = errors;
if(errors === _errs63){
if(typeof data28 === "string"){
if(data28.length > 64){
const err70 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/5/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err70];
}
else {
vErrors.push(err70);
}
errors++;
}
else {
if(data28.length < 1){
const err71 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/5/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err71];
}
else {
vErrors.push(err71);
}
errors++;
}
}
}
else {
const err72 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/5/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err72];
}
else {
vErrors.push(err72);
}
errors++;
}
}
var valid6 = _errs63 === errors;
}
else {
var valid6 = true;
}
if(valid6){
if(data.sessionId !== undefined){
let data29 = data.sessionId;
const _errs65 = errors;
if(errors === _errs65){
if(typeof data29 === "string"){
if(data29.length > 128){
const err73 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/5/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err73];
}
else {
vErrors.push(err73);
}
errors++;
}
else {
if(data29.length < 1){
const err74 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/5/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err74];
}
else {
vErrors.push(err74);
}
errors++;
}
}
}
else {
const err75 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/5/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err75];
}
else {
vErrors.push(err75);
}
errors++;
}
}
var valid6 = _errs65 === errors;
}
else {
var valid6 = true;
}
if(valid6){
if(data.generation !== undefined){
let data30 = data.generation;
const _errs67 = errors;
if(!(((typeof data30 == "number") && (!(data30 % 1) && !isNaN(data30))) && (isFinite(data30)))){
const err76 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/5/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err76];
}
else {
vErrors.push(err76);
}
errors++;
}
if(errors === _errs67){
if((typeof data30 == "number") && (isFinite(data30))){
if(data30 > 2147483647 || isNaN(data30)){
const err77 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/5/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err77];
}
else {
vErrors.push(err77);
}
errors++;
}
else {
if(data30 < 1 || isNaN(data30)){
const err78 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/5/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err78];
}
else {
vErrors.push(err78);
}
errors++;
}
}
}
}
var valid6 = _errs67 === errors;
}
else {
var valid6 = true;
}
if(valid6){
if(data.token !== undefined){
let data31 = data.token;
const _errs69 = errors;
if(errors === _errs69){
if(typeof data31 === "string"){
if(data31.length > 128){
const err79 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/5/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err79];
}
else {
vErrors.push(err79);
}
errors++;
}
else {
if(data31.length < 1){
const err80 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/5/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err80];
}
else {
vErrors.push(err80);
}
errors++;
}
}
}
else {
const err81 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/5/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err81];
}
else {
vErrors.push(err81);
}
errors++;
}
}
var valid6 = _errs69 === errors;
}
else {
var valid6 = true;
}
}
}
}
}
}
}
}
}
else {
const err82 = {instancePath,schemaPath:"#/oneOf/5/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err82];
}
else {
vErrors.push(err82);
}
errors++;
}
}
var _valid0 = _errs58 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 5];
}
else {
if(_valid0){
valid0 = true;
passing0 = 5;
}
const _errs71 = errors;
if(errors === _errs71){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing6;
if((((((((data.version === undefined) && (missing6 = "version")) || ((data.type === undefined) && (missing6 = "type"))) || ((data.requestId === undefined) && (missing6 = "requestId"))) || ((data.sessionId === undefined) && (missing6 = "sessionId"))) || ((data.generation === undefined) && (missing6 = "generation"))) || ((data.token === undefined) && (missing6 = "token"))) || ((data.reason === undefined) && (missing6 = "reason"))){
const err83 = {instancePath,schemaPath:"#/oneOf/6/required",keyword:"required",params:{missingProperty: missing6},message:"must have required property '"+missing6+"'"};
if(vErrors === null){
vErrors = [err83];
}
else {
vErrors.push(err83);
}
errors++;
}
else {
const _errs73 = errors;
for(const key6 in data){
if(!(((((((key6 === "version") || (key6 === "type")) || (key6 === "requestId")) || (key6 === "sessionId")) || (key6 === "generation")) || (key6 === "token")) || (key6 === "reason"))){
const err84 = {instancePath,schemaPath:"#/oneOf/6/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key6},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err84];
}
else {
vErrors.push(err84);
}
errors++;
break;
}
}
if(_errs73 === errors){
if(data.version !== undefined){
const _errs74 = errors;
if(1 !== data.version){
const err85 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/6/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err85];
}
else {
vErrors.push(err85);
}
errors++;
}
var valid7 = _errs74 === errors;
}
else {
var valid7 = true;
}
if(valid7){
if(data.type !== undefined){
const _errs75 = errors;
if("reject" !== data.type){
const err86 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/6/properties/type/const",keyword:"const",params:{allowedValue: "reject"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err86];
}
else {
vErrors.push(err86);
}
errors++;
}
var valid7 = _errs75 === errors;
}
else {
var valid7 = true;
}
if(valid7){
if(data.requestId !== undefined){
let data34 = data.requestId;
const _errs76 = errors;
if(errors === _errs76){
if(typeof data34 === "string"){
if(data34.length > 64){
const err87 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/6/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err87];
}
else {
vErrors.push(err87);
}
errors++;
}
else {
if(data34.length < 1){
const err88 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/6/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err88];
}
else {
vErrors.push(err88);
}
errors++;
}
}
}
else {
const err89 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/6/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err89];
}
else {
vErrors.push(err89);
}
errors++;
}
}
var valid7 = _errs76 === errors;
}
else {
var valid7 = true;
}
if(valid7){
if(data.sessionId !== undefined){
let data35 = data.sessionId;
const _errs78 = errors;
if(errors === _errs78){
if(typeof data35 === "string"){
if(data35.length > 128){
const err90 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/6/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err90];
}
else {
vErrors.push(err90);
}
errors++;
}
else {
if(data35.length < 1){
const err91 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/6/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err91];
}
else {
vErrors.push(err91);
}
errors++;
}
}
}
else {
const err92 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/6/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err92];
}
else {
vErrors.push(err92);
}
errors++;
}
}
var valid7 = _errs78 === errors;
}
else {
var valid7 = true;
}
if(valid7){
if(data.generation !== undefined){
let data36 = data.generation;
const _errs80 = errors;
if(!(((typeof data36 == "number") && (!(data36 % 1) && !isNaN(data36))) && (isFinite(data36)))){
const err93 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/6/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err93];
}
else {
vErrors.push(err93);
}
errors++;
}
if(errors === _errs80){
if((typeof data36 == "number") && (isFinite(data36))){
if(data36 > 2147483647 || isNaN(data36)){
const err94 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/6/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err94];
}
else {
vErrors.push(err94);
}
errors++;
}
else {
if(data36 < 1 || isNaN(data36)){
const err95 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/6/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err95];
}
else {
vErrors.push(err95);
}
errors++;
}
}
}
}
var valid7 = _errs80 === errors;
}
else {
var valid7 = true;
}
if(valid7){
if(data.token !== undefined){
let data37 = data.token;
const _errs82 = errors;
if(errors === _errs82){
if(typeof data37 === "string"){
if(data37.length > 128){
const err96 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/6/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err96];
}
else {
vErrors.push(err96);
}
errors++;
}
else {
if(data37.length < 1){
const err97 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/6/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err97];
}
else {
vErrors.push(err97);
}
errors++;
}
}
}
else {
const err98 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/6/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err98];
}
else {
vErrors.push(err98);
}
errors++;
}
}
var valid7 = _errs82 === errors;
}
else {
var valid7 = true;
}
if(valid7){
if(data.reason !== undefined){
let data38 = data.reason;
const _errs84 = errors;
if(!(((((((((((data38 === "INVALID_MESSAGE") || (data38 === "UNSUPPORTED_VERSION")) || (data38 === "EXPIRED_CODE")) || (data38 === "BUSY")) || (data38 === "UNAUTHORIZED")) || (data38 === "STALE_SESSION")) || (data38 === "INVALID_STATE")) || (data38 === "RATE_LIMITED")) || (data38 === "SIGNAL_OVERFLOW")) || (data38 === "UNSUPPORTED_MEDIA")) || (data38 === "TIMEOUT"))){
const err99 = {instancePath:instancePath+"/reason",schemaPath:"#/oneOf/6/properties/reason/enum",keyword:"enum",params:{allowedValues: schema11.oneOf[6].properties.reason.enum},message:"must be equal to one of the allowed values"};
if(vErrors === null){
vErrors = [err99];
}
else {
vErrors.push(err99);
}
errors++;
}
var valid7 = _errs84 === errors;
}
else {
var valid7 = true;
}
}
}
}
}
}
}
}
}
}
else {
const err100 = {instancePath,schemaPath:"#/oneOf/6/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err100];
}
else {
vErrors.push(err100);
}
errors++;
}
}
var _valid0 = _errs71 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 6];
}
else {
if(_valid0){
valid0 = true;
passing0 = 6;
}
const _errs85 = errors;
if(errors === _errs85){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing7;
if(((((((data.version === undefined) && (missing7 = "version")) || ((data.type === undefined) && (missing7 = "type"))) || ((data.requestId === undefined) && (missing7 = "requestId"))) || ((data.sessionId === undefined) && (missing7 = "sessionId"))) || ((data.generation === undefined) && (missing7 = "generation"))) || ((data.token === undefined) && (missing7 = "token"))){
const err101 = {instancePath,schemaPath:"#/oneOf/7/required",keyword:"required",params:{missingProperty: missing7},message:"must have required property '"+missing7+"'"};
if(vErrors === null){
vErrors = [err101];
}
else {
vErrors.push(err101);
}
errors++;
}
else {
const _errs87 = errors;
for(const key7 in data){
if(!((((((key7 === "version") || (key7 === "type")) || (key7 === "requestId")) || (key7 === "sessionId")) || (key7 === "generation")) || (key7 === "token"))){
const err102 = {instancePath,schemaPath:"#/oneOf/7/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key7},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err102];
}
else {
vErrors.push(err102);
}
errors++;
break;
}
}
if(_errs87 === errors){
if(data.version !== undefined){
const _errs88 = errors;
if(1 !== data.version){
const err103 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/7/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err103];
}
else {
vErrors.push(err103);
}
errors++;
}
var valid8 = _errs88 === errors;
}
else {
var valid8 = true;
}
if(valid8){
if(data.type !== undefined){
const _errs89 = errors;
if("paired" !== data.type){
const err104 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/7/properties/type/const",keyword:"const",params:{allowedValue: "paired"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err104];
}
else {
vErrors.push(err104);
}
errors++;
}
var valid8 = _errs89 === errors;
}
else {
var valid8 = true;
}
if(valid8){
if(data.requestId !== undefined){
let data41 = data.requestId;
const _errs90 = errors;
if(errors === _errs90){
if(typeof data41 === "string"){
if(data41.length > 64){
const err105 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/7/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err105];
}
else {
vErrors.push(err105);
}
errors++;
}
else {
if(data41.length < 1){
const err106 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/7/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err106];
}
else {
vErrors.push(err106);
}
errors++;
}
}
}
else {
const err107 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/7/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err107];
}
else {
vErrors.push(err107);
}
errors++;
}
}
var valid8 = _errs90 === errors;
}
else {
var valid8 = true;
}
if(valid8){
if(data.sessionId !== undefined){
let data42 = data.sessionId;
const _errs92 = errors;
if(errors === _errs92){
if(typeof data42 === "string"){
if(data42.length > 128){
const err108 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/7/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err108];
}
else {
vErrors.push(err108);
}
errors++;
}
else {
if(data42.length < 1){
const err109 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/7/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err109];
}
else {
vErrors.push(err109);
}
errors++;
}
}
}
else {
const err110 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/7/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err110];
}
else {
vErrors.push(err110);
}
errors++;
}
}
var valid8 = _errs92 === errors;
}
else {
var valid8 = true;
}
if(valid8){
if(data.generation !== undefined){
let data43 = data.generation;
const _errs94 = errors;
if(!(((typeof data43 == "number") && (!(data43 % 1) && !isNaN(data43))) && (isFinite(data43)))){
const err111 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/7/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err111];
}
else {
vErrors.push(err111);
}
errors++;
}
if(errors === _errs94){
if((typeof data43 == "number") && (isFinite(data43))){
if(data43 > 2147483647 || isNaN(data43)){
const err112 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/7/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err112];
}
else {
vErrors.push(err112);
}
errors++;
}
else {
if(data43 < 1 || isNaN(data43)){
const err113 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/7/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err113];
}
else {
vErrors.push(err113);
}
errors++;
}
}
}
}
var valid8 = _errs94 === errors;
}
else {
var valid8 = true;
}
if(valid8){
if(data.token !== undefined){
let data44 = data.token;
const _errs96 = errors;
if(errors === _errs96){
if(typeof data44 === "string"){
if(data44.length > 128){
const err114 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/7/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err114];
}
else {
vErrors.push(err114);
}
errors++;
}
else {
if(data44.length < 1){
const err115 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/7/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err115];
}
else {
vErrors.push(err115);
}
errors++;
}
}
}
else {
const err116 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/7/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err116];
}
else {
vErrors.push(err116);
}
errors++;
}
}
var valid8 = _errs96 === errors;
}
else {
var valid8 = true;
}
}
}
}
}
}
}
}
}
else {
const err117 = {instancePath,schemaPath:"#/oneOf/7/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err117];
}
else {
vErrors.push(err117);
}
errors++;
}
}
var _valid0 = _errs85 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 7];
}
else {
if(_valid0){
valid0 = true;
passing0 = 7;
}
const _errs98 = errors;
if(errors === _errs98){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing8;
if((((((((data.version === undefined) && (missing8 = "version")) || ((data.type === undefined) && (missing8 = "type"))) || ((data.requestId === undefined) && (missing8 = "requestId"))) || ((data.sessionId === undefined) && (missing8 = "sessionId"))) || ((data.generation === undefined) && (missing8 = "generation"))) || ((data.token === undefined) && (missing8 = "token"))) || ((data.sdp === undefined) && (missing8 = "sdp"))){
const err118 = {instancePath,schemaPath:"#/oneOf/8/required",keyword:"required",params:{missingProperty: missing8},message:"must have required property '"+missing8+"'"};
if(vErrors === null){
vErrors = [err118];
}
else {
vErrors.push(err118);
}
errors++;
}
else {
const _errs100 = errors;
for(const key8 in data){
if(!(((((((key8 === "version") || (key8 === "type")) || (key8 === "requestId")) || (key8 === "sessionId")) || (key8 === "generation")) || (key8 === "token")) || (key8 === "sdp"))){
const err119 = {instancePath,schemaPath:"#/oneOf/8/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key8},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err119];
}
else {
vErrors.push(err119);
}
errors++;
break;
}
}
if(_errs100 === errors){
if(data.version !== undefined){
const _errs101 = errors;
if(1 !== data.version){
const err120 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/8/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err120];
}
else {
vErrors.push(err120);
}
errors++;
}
var valid9 = _errs101 === errors;
}
else {
var valid9 = true;
}
if(valid9){
if(data.type !== undefined){
const _errs102 = errors;
if("offer" !== data.type){
const err121 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/8/properties/type/const",keyword:"const",params:{allowedValue: "offer"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err121];
}
else {
vErrors.push(err121);
}
errors++;
}
var valid9 = _errs102 === errors;
}
else {
var valid9 = true;
}
if(valid9){
if(data.requestId !== undefined){
let data47 = data.requestId;
const _errs103 = errors;
if(errors === _errs103){
if(typeof data47 === "string"){
if(data47.length > 64){
const err122 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/8/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err122];
}
else {
vErrors.push(err122);
}
errors++;
}
else {
if(data47.length < 1){
const err123 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/8/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err123];
}
else {
vErrors.push(err123);
}
errors++;
}
}
}
else {
const err124 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/8/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err124];
}
else {
vErrors.push(err124);
}
errors++;
}
}
var valid9 = _errs103 === errors;
}
else {
var valid9 = true;
}
if(valid9){
if(data.sessionId !== undefined){
let data48 = data.sessionId;
const _errs105 = errors;
if(errors === _errs105){
if(typeof data48 === "string"){
if(data48.length > 128){
const err125 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/8/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err125];
}
else {
vErrors.push(err125);
}
errors++;
}
else {
if(data48.length < 1){
const err126 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/8/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err126];
}
else {
vErrors.push(err126);
}
errors++;
}
}
}
else {
const err127 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/8/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err127];
}
else {
vErrors.push(err127);
}
errors++;
}
}
var valid9 = _errs105 === errors;
}
else {
var valid9 = true;
}
if(valid9){
if(data.generation !== undefined){
let data49 = data.generation;
const _errs107 = errors;
if(!(((typeof data49 == "number") && (!(data49 % 1) && !isNaN(data49))) && (isFinite(data49)))){
const err128 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/8/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err128];
}
else {
vErrors.push(err128);
}
errors++;
}
if(errors === _errs107){
if((typeof data49 == "number") && (isFinite(data49))){
if(data49 > 2147483647 || isNaN(data49)){
const err129 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/8/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err129];
}
else {
vErrors.push(err129);
}
errors++;
}
else {
if(data49 < 1 || isNaN(data49)){
const err130 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/8/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err130];
}
else {
vErrors.push(err130);
}
errors++;
}
}
}
}
var valid9 = _errs107 === errors;
}
else {
var valid9 = true;
}
if(valid9){
if(data.token !== undefined){
let data50 = data.token;
const _errs109 = errors;
if(errors === _errs109){
if(typeof data50 === "string"){
if(data50.length > 128){
const err131 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/8/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err131];
}
else {
vErrors.push(err131);
}
errors++;
}
else {
if(data50.length < 1){
const err132 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/8/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err132];
}
else {
vErrors.push(err132);
}
errors++;
}
}
}
else {
const err133 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/8/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err133];
}
else {
vErrors.push(err133);
}
errors++;
}
}
var valid9 = _errs109 === errors;
}
else {
var valid9 = true;
}
if(valid9){
if(data.sdp !== undefined){
let data51 = data.sdp;
const _errs111 = errors;
if(errors === _errs111){
if(typeof data51 === "string"){
if(data51.length > 49152){
const err134 = {instancePath:instancePath+"/sdp",schemaPath:"#/oneOf/8/properties/sdp/maxLength",keyword:"maxLength",params:{limit: 49152},message:"must NOT have more than 49152 characters"};
if(vErrors === null){
vErrors = [err134];
}
else {
vErrors.push(err134);
}
errors++;
}
else {
if(data51.length < 1){
const err135 = {instancePath:instancePath+"/sdp",schemaPath:"#/oneOf/8/properties/sdp/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err135];
}
else {
vErrors.push(err135);
}
errors++;
}
}
}
else {
const err136 = {instancePath:instancePath+"/sdp",schemaPath:"#/oneOf/8/properties/sdp/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err136];
}
else {
vErrors.push(err136);
}
errors++;
}
}
var valid9 = _errs111 === errors;
}
else {
var valid9 = true;
}
}
}
}
}
}
}
}
}
}
else {
const err137 = {instancePath,schemaPath:"#/oneOf/8/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err137];
}
else {
vErrors.push(err137);
}
errors++;
}
}
var _valid0 = _errs98 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 8];
}
else {
if(_valid0){
valid0 = true;
passing0 = 8;
}
const _errs113 = errors;
if(errors === _errs113){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing9;
if((((((((data.version === undefined) && (missing9 = "version")) || ((data.type === undefined) && (missing9 = "type"))) || ((data.requestId === undefined) && (missing9 = "requestId"))) || ((data.sessionId === undefined) && (missing9 = "sessionId"))) || ((data.generation === undefined) && (missing9 = "generation"))) || ((data.token === undefined) && (missing9 = "token"))) || ((data.sdp === undefined) && (missing9 = "sdp"))){
const err138 = {instancePath,schemaPath:"#/oneOf/9/required",keyword:"required",params:{missingProperty: missing9},message:"must have required property '"+missing9+"'"};
if(vErrors === null){
vErrors = [err138];
}
else {
vErrors.push(err138);
}
errors++;
}
else {
const _errs115 = errors;
for(const key9 in data){
if(!(((((((key9 === "version") || (key9 === "type")) || (key9 === "requestId")) || (key9 === "sessionId")) || (key9 === "generation")) || (key9 === "token")) || (key9 === "sdp"))){
const err139 = {instancePath,schemaPath:"#/oneOf/9/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key9},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err139];
}
else {
vErrors.push(err139);
}
errors++;
break;
}
}
if(_errs115 === errors){
if(data.version !== undefined){
const _errs116 = errors;
if(1 !== data.version){
const err140 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/9/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err140];
}
else {
vErrors.push(err140);
}
errors++;
}
var valid10 = _errs116 === errors;
}
else {
var valid10 = true;
}
if(valid10){
if(data.type !== undefined){
const _errs117 = errors;
if("answer" !== data.type){
const err141 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/9/properties/type/const",keyword:"const",params:{allowedValue: "answer"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err141];
}
else {
vErrors.push(err141);
}
errors++;
}
var valid10 = _errs117 === errors;
}
else {
var valid10 = true;
}
if(valid10){
if(data.requestId !== undefined){
let data54 = data.requestId;
const _errs118 = errors;
if(errors === _errs118){
if(typeof data54 === "string"){
if(data54.length > 64){
const err142 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/9/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err142];
}
else {
vErrors.push(err142);
}
errors++;
}
else {
if(data54.length < 1){
const err143 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/9/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err143];
}
else {
vErrors.push(err143);
}
errors++;
}
}
}
else {
const err144 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/9/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err144];
}
else {
vErrors.push(err144);
}
errors++;
}
}
var valid10 = _errs118 === errors;
}
else {
var valid10 = true;
}
if(valid10){
if(data.sessionId !== undefined){
let data55 = data.sessionId;
const _errs120 = errors;
if(errors === _errs120){
if(typeof data55 === "string"){
if(data55.length > 128){
const err145 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/9/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err145];
}
else {
vErrors.push(err145);
}
errors++;
}
else {
if(data55.length < 1){
const err146 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/9/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err146];
}
else {
vErrors.push(err146);
}
errors++;
}
}
}
else {
const err147 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/9/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err147];
}
else {
vErrors.push(err147);
}
errors++;
}
}
var valid10 = _errs120 === errors;
}
else {
var valid10 = true;
}
if(valid10){
if(data.generation !== undefined){
let data56 = data.generation;
const _errs122 = errors;
if(!(((typeof data56 == "number") && (!(data56 % 1) && !isNaN(data56))) && (isFinite(data56)))){
const err148 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/9/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err148];
}
else {
vErrors.push(err148);
}
errors++;
}
if(errors === _errs122){
if((typeof data56 == "number") && (isFinite(data56))){
if(data56 > 2147483647 || isNaN(data56)){
const err149 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/9/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err149];
}
else {
vErrors.push(err149);
}
errors++;
}
else {
if(data56 < 1 || isNaN(data56)){
const err150 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/9/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err150];
}
else {
vErrors.push(err150);
}
errors++;
}
}
}
}
var valid10 = _errs122 === errors;
}
else {
var valid10 = true;
}
if(valid10){
if(data.token !== undefined){
let data57 = data.token;
const _errs124 = errors;
if(errors === _errs124){
if(typeof data57 === "string"){
if(data57.length > 128){
const err151 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/9/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err151];
}
else {
vErrors.push(err151);
}
errors++;
}
else {
if(data57.length < 1){
const err152 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/9/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err152];
}
else {
vErrors.push(err152);
}
errors++;
}
}
}
else {
const err153 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/9/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err153];
}
else {
vErrors.push(err153);
}
errors++;
}
}
var valid10 = _errs124 === errors;
}
else {
var valid10 = true;
}
if(valid10){
if(data.sdp !== undefined){
let data58 = data.sdp;
const _errs126 = errors;
if(errors === _errs126){
if(typeof data58 === "string"){
if(data58.length > 49152){
const err154 = {instancePath:instancePath+"/sdp",schemaPath:"#/oneOf/9/properties/sdp/maxLength",keyword:"maxLength",params:{limit: 49152},message:"must NOT have more than 49152 characters"};
if(vErrors === null){
vErrors = [err154];
}
else {
vErrors.push(err154);
}
errors++;
}
else {
if(data58.length < 1){
const err155 = {instancePath:instancePath+"/sdp",schemaPath:"#/oneOf/9/properties/sdp/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err155];
}
else {
vErrors.push(err155);
}
errors++;
}
}
}
else {
const err156 = {instancePath:instancePath+"/sdp",schemaPath:"#/oneOf/9/properties/sdp/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err156];
}
else {
vErrors.push(err156);
}
errors++;
}
}
var valid10 = _errs126 === errors;
}
else {
var valid10 = true;
}
}
}
}
}
}
}
}
}
}
else {
const err157 = {instancePath,schemaPath:"#/oneOf/9/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err157];
}
else {
vErrors.push(err157);
}
errors++;
}
}
var _valid0 = _errs113 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 9];
}
else {
if(_valid0){
valid0 = true;
passing0 = 9;
}
const _errs128 = errors;
if(errors === _errs128){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing10;
if((((((((((data.version === undefined) && (missing10 = "version")) || ((data.type === undefined) && (missing10 = "type"))) || ((data.requestId === undefined) && (missing10 = "requestId"))) || ((data.sessionId === undefined) && (missing10 = "sessionId"))) || ((data.generation === undefined) && (missing10 = "generation"))) || ((data.token === undefined) && (missing10 = "token"))) || ((data.candidate === undefined) && (missing10 = "candidate"))) || ((data.sdpMid === undefined) && (missing10 = "sdpMid"))) || ((data.sdpMLineIndex === undefined) && (missing10 = "sdpMLineIndex"))){
const err158 = {instancePath,schemaPath:"#/oneOf/10/required",keyword:"required",params:{missingProperty: missing10},message:"must have required property '"+missing10+"'"};
if(vErrors === null){
vErrors = [err158];
}
else {
vErrors.push(err158);
}
errors++;
}
else {
const _errs130 = errors;
for(const key10 in data){
if(!(func2.call(schema11.oneOf[10].properties, key10))){
const err159 = {instancePath,schemaPath:"#/oneOf/10/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key10},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err159];
}
else {
vErrors.push(err159);
}
errors++;
break;
}
}
if(_errs130 === errors){
if(data.version !== undefined){
const _errs131 = errors;
if(1 !== data.version){
const err160 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/10/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err160];
}
else {
vErrors.push(err160);
}
errors++;
}
var valid11 = _errs131 === errors;
}
else {
var valid11 = true;
}
if(valid11){
if(data.type !== undefined){
const _errs132 = errors;
if("ice" !== data.type){
const err161 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/10/properties/type/const",keyword:"const",params:{allowedValue: "ice"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err161];
}
else {
vErrors.push(err161);
}
errors++;
}
var valid11 = _errs132 === errors;
}
else {
var valid11 = true;
}
if(valid11){
if(data.requestId !== undefined){
let data61 = data.requestId;
const _errs133 = errors;
if(errors === _errs133){
if(typeof data61 === "string"){
if(data61.length > 64){
const err162 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/10/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err162];
}
else {
vErrors.push(err162);
}
errors++;
}
else {
if(data61.length < 1){
const err163 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/10/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err163];
}
else {
vErrors.push(err163);
}
errors++;
}
}
}
else {
const err164 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/10/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err164];
}
else {
vErrors.push(err164);
}
errors++;
}
}
var valid11 = _errs133 === errors;
}
else {
var valid11 = true;
}
if(valid11){
if(data.sessionId !== undefined){
let data62 = data.sessionId;
const _errs135 = errors;
if(errors === _errs135){
if(typeof data62 === "string"){
if(data62.length > 128){
const err165 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/10/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err165];
}
else {
vErrors.push(err165);
}
errors++;
}
else {
if(data62.length < 1){
const err166 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/10/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err166];
}
else {
vErrors.push(err166);
}
errors++;
}
}
}
else {
const err167 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/10/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err167];
}
else {
vErrors.push(err167);
}
errors++;
}
}
var valid11 = _errs135 === errors;
}
else {
var valid11 = true;
}
if(valid11){
if(data.generation !== undefined){
let data63 = data.generation;
const _errs137 = errors;
if(!(((typeof data63 == "number") && (!(data63 % 1) && !isNaN(data63))) && (isFinite(data63)))){
const err168 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/10/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err168];
}
else {
vErrors.push(err168);
}
errors++;
}
if(errors === _errs137){
if((typeof data63 == "number") && (isFinite(data63))){
if(data63 > 2147483647 || isNaN(data63)){
const err169 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/10/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err169];
}
else {
vErrors.push(err169);
}
errors++;
}
else {
if(data63 < 1 || isNaN(data63)){
const err170 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/10/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err170];
}
else {
vErrors.push(err170);
}
errors++;
}
}
}
}
var valid11 = _errs137 === errors;
}
else {
var valid11 = true;
}
if(valid11){
if(data.token !== undefined){
let data64 = data.token;
const _errs139 = errors;
if(errors === _errs139){
if(typeof data64 === "string"){
if(data64.length > 128){
const err171 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/10/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err171];
}
else {
vErrors.push(err171);
}
errors++;
}
else {
if(data64.length < 1){
const err172 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/10/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err172];
}
else {
vErrors.push(err172);
}
errors++;
}
}
}
else {
const err173 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/10/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err173];
}
else {
vErrors.push(err173);
}
errors++;
}
}
var valid11 = _errs139 === errors;
}
else {
var valid11 = true;
}
if(valid11){
if(data.candidate !== undefined){
let data65 = data.candidate;
const _errs141 = errors;
if((typeof data65 !== "string") && (data65 !== null)){
const err174 = {instancePath:instancePath+"/candidate",schemaPath:"#/oneOf/10/properties/candidate/type",keyword:"type",params:{type: schema11.oneOf[10].properties.candidate.type},message:"must be string,null"};
if(vErrors === null){
vErrors = [err174];
}
else {
vErrors.push(err174);
}
errors++;
}
if(errors === _errs141){
if(typeof data65 === "string"){
if(data65.length > 2048){
const err175 = {instancePath:instancePath+"/candidate",schemaPath:"#/oneOf/10/properties/candidate/maxLength",keyword:"maxLength",params:{limit: 2048},message:"must NOT have more than 2048 characters"};
if(vErrors === null){
vErrors = [err175];
}
else {
vErrors.push(err175);
}
errors++;
}
}
}
var valid11 = _errs141 === errors;
}
else {
var valid11 = true;
}
if(valid11){
if(data.sdpMid !== undefined){
let data66 = data.sdpMid;
const _errs143 = errors;
if((typeof data66 !== "string") && (data66 !== null)){
const err176 = {instancePath:instancePath+"/sdpMid",schemaPath:"#/oneOf/10/properties/sdpMid/type",keyword:"type",params:{type: schema11.oneOf[10].properties.sdpMid.type},message:"must be string,null"};
if(vErrors === null){
vErrors = [err176];
}
else {
vErrors.push(err176);
}
errors++;
}
if(errors === _errs143){
if(typeof data66 === "string"){
if(data66.length > 64){
const err177 = {instancePath:instancePath+"/sdpMid",schemaPath:"#/oneOf/10/properties/sdpMid/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err177];
}
else {
vErrors.push(err177);
}
errors++;
}
}
}
var valid11 = _errs143 === errors;
}
else {
var valid11 = true;
}
if(valid11){
if(data.sdpMLineIndex !== undefined){
let data67 = data.sdpMLineIndex;
const _errs145 = errors;
if((!(((typeof data67 == "number") && (!(data67 % 1) && !isNaN(data67))) && (isFinite(data67)))) && (data67 !== null)){
const err178 = {instancePath:instancePath+"/sdpMLineIndex",schemaPath:"#/oneOf/10/properties/sdpMLineIndex/type",keyword:"type",params:{type: schema11.oneOf[10].properties.sdpMLineIndex.type},message:"must be integer,null"};
if(vErrors === null){
vErrors = [err178];
}
else {
vErrors.push(err178);
}
errors++;
}
if(errors === _errs145){
if((typeof data67 == "number") && (isFinite(data67))){
if(data67 > 8 || isNaN(data67)){
const err179 = {instancePath:instancePath+"/sdpMLineIndex",schemaPath:"#/oneOf/10/properties/sdpMLineIndex/maximum",keyword:"maximum",params:{comparison: "<=", limit: 8},message:"must be <= 8"};
if(vErrors === null){
vErrors = [err179];
}
else {
vErrors.push(err179);
}
errors++;
}
else {
if(data67 < 0 || isNaN(data67)){
const err180 = {instancePath:instancePath+"/sdpMLineIndex",schemaPath:"#/oneOf/10/properties/sdpMLineIndex/minimum",keyword:"minimum",params:{comparison: ">=", limit: 0},message:"must be >= 0"};
if(vErrors === null){
vErrors = [err180];
}
else {
vErrors.push(err180);
}
errors++;
}
}
}
}
var valid11 = _errs145 === errors;
}
else {
var valid11 = true;
}
}
}
}
}
}
}
}
}
}
}
}
else {
const err181 = {instancePath,schemaPath:"#/oneOf/10/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err181];
}
else {
vErrors.push(err181);
}
errors++;
}
}
var _valid0 = _errs128 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 10];
}
else {
if(_valid0){
valid0 = true;
passing0 = 10;
}
const _errs147 = errors;
if(errors === _errs147){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing11;
if((((((((data.version === undefined) && (missing11 = "version")) || ((data.type === undefined) && (missing11 = "type"))) || ((data.requestId === undefined) && (missing11 = "requestId"))) || ((data.sessionId === undefined) && (missing11 = "sessionId"))) || ((data.generation === undefined) && (missing11 = "generation"))) || ((data.token === undefined) && (missing11 = "token"))) || ((data.state === undefined) && (missing11 = "state"))){
const err182 = {instancePath,schemaPath:"#/oneOf/11/required",keyword:"required",params:{missingProperty: missing11},message:"must have required property '"+missing11+"'"};
if(vErrors === null){
vErrors = [err182];
}
else {
vErrors.push(err182);
}
errors++;
}
else {
const _errs149 = errors;
for(const key11 in data){
if(!(((((((key11 === "version") || (key11 === "type")) || (key11 === "requestId")) || (key11 === "sessionId")) || (key11 === "generation")) || (key11 === "token")) || (key11 === "state"))){
const err183 = {instancePath,schemaPath:"#/oneOf/11/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key11},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err183];
}
else {
vErrors.push(err183);
}
errors++;
break;
}
}
if(_errs149 === errors){
if(data.version !== undefined){
const _errs150 = errors;
if(1 !== data.version){
const err184 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/11/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err184];
}
else {
vErrors.push(err184);
}
errors++;
}
var valid12 = _errs150 === errors;
}
else {
var valid12 = true;
}
if(valid12){
if(data.type !== undefined){
const _errs151 = errors;
if("status" !== data.type){
const err185 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/11/properties/type/const",keyword:"const",params:{allowedValue: "status"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err185];
}
else {
vErrors.push(err185);
}
errors++;
}
var valid12 = _errs151 === errors;
}
else {
var valid12 = true;
}
if(valid12){
if(data.requestId !== undefined){
let data70 = data.requestId;
const _errs152 = errors;
if(errors === _errs152){
if(typeof data70 === "string"){
if(data70.length > 64){
const err186 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/11/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err186];
}
else {
vErrors.push(err186);
}
errors++;
}
else {
if(data70.length < 1){
const err187 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/11/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err187];
}
else {
vErrors.push(err187);
}
errors++;
}
}
}
else {
const err188 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/11/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err188];
}
else {
vErrors.push(err188);
}
errors++;
}
}
var valid12 = _errs152 === errors;
}
else {
var valid12 = true;
}
if(valid12){
if(data.sessionId !== undefined){
let data71 = data.sessionId;
const _errs154 = errors;
if(errors === _errs154){
if(typeof data71 === "string"){
if(data71.length > 128){
const err189 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/11/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err189];
}
else {
vErrors.push(err189);
}
errors++;
}
else {
if(data71.length < 1){
const err190 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/11/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err190];
}
else {
vErrors.push(err190);
}
errors++;
}
}
}
else {
const err191 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/11/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err191];
}
else {
vErrors.push(err191);
}
errors++;
}
}
var valid12 = _errs154 === errors;
}
else {
var valid12 = true;
}
if(valid12){
if(data.generation !== undefined){
let data72 = data.generation;
const _errs156 = errors;
if(!(((typeof data72 == "number") && (!(data72 % 1) && !isNaN(data72))) && (isFinite(data72)))){
const err192 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/11/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err192];
}
else {
vErrors.push(err192);
}
errors++;
}
if(errors === _errs156){
if((typeof data72 == "number") && (isFinite(data72))){
if(data72 > 2147483647 || isNaN(data72)){
const err193 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/11/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err193];
}
else {
vErrors.push(err193);
}
errors++;
}
else {
if(data72 < 1 || isNaN(data72)){
const err194 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/11/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err194];
}
else {
vErrors.push(err194);
}
errors++;
}
}
}
}
var valid12 = _errs156 === errors;
}
else {
var valid12 = true;
}
if(valid12){
if(data.token !== undefined){
let data73 = data.token;
const _errs158 = errors;
if(errors === _errs158){
if(typeof data73 === "string"){
if(data73.length > 128){
const err195 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/11/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err195];
}
else {
vErrors.push(err195);
}
errors++;
}
else {
if(data73.length < 1){
const err196 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/11/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err196];
}
else {
vErrors.push(err196);
}
errors++;
}
}
}
else {
const err197 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/11/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err197];
}
else {
vErrors.push(err197);
}
errors++;
}
}
var valid12 = _errs158 === errors;
}
else {
var valid12 = true;
}
if(valid12){
if(data.state !== undefined){
let data74 = data.state;
const _errs160 = errors;
if(!((data74 === "connecting") || (data74 === "playing"))){
const err198 = {instancePath:instancePath+"/state",schemaPath:"#/oneOf/11/properties/state/enum",keyword:"enum",params:{allowedValues: schema11.oneOf[11].properties.state.enum},message:"must be equal to one of the allowed values"};
if(vErrors === null){
vErrors = [err198];
}
else {
vErrors.push(err198);
}
errors++;
}
var valid12 = _errs160 === errors;
}
else {
var valid12 = true;
}
}
}
}
}
}
}
}
}
}
else {
const err199 = {instancePath,schemaPath:"#/oneOf/11/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err199];
}
else {
vErrors.push(err199);
}
errors++;
}
}
var _valid0 = _errs147 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 11];
}
else {
if(_valid0){
valid0 = true;
passing0 = 11;
}
const _errs161 = errors;
if(errors === _errs161){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing12;
if((((((((data.version === undefined) && (missing12 = "version")) || ((data.type === undefined) && (missing12 = "type"))) || ((data.requestId === undefined) && (missing12 = "requestId"))) || ((data.sessionId === undefined) && (missing12 = "sessionId"))) || ((data.generation === undefined) && (missing12 = "generation"))) || ((data.token === undefined) && (missing12 = "token"))) || ((data.reason === undefined) && (missing12 = "reason"))){
const err200 = {instancePath,schemaPath:"#/oneOf/12/required",keyword:"required",params:{missingProperty: missing12},message:"must have required property '"+missing12+"'"};
if(vErrors === null){
vErrors = [err200];
}
else {
vErrors.push(err200);
}
errors++;
}
else {
const _errs163 = errors;
for(const key12 in data){
if(!(((((((key12 === "version") || (key12 === "type")) || (key12 === "requestId")) || (key12 === "sessionId")) || (key12 === "generation")) || (key12 === "token")) || (key12 === "reason"))){
const err201 = {instancePath,schemaPath:"#/oneOf/12/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key12},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err201];
}
else {
vErrors.push(err201);
}
errors++;
break;
}
}
if(_errs163 === errors){
if(data.version !== undefined){
const _errs164 = errors;
if(1 !== data.version){
const err202 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/12/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err202];
}
else {
vErrors.push(err202);
}
errors++;
}
var valid13 = _errs164 === errors;
}
else {
var valid13 = true;
}
if(valid13){
if(data.type !== undefined){
const _errs165 = errors;
if("end" !== data.type){
const err203 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/12/properties/type/const",keyword:"const",params:{allowedValue: "end"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err203];
}
else {
vErrors.push(err203);
}
errors++;
}
var valid13 = _errs165 === errors;
}
else {
var valid13 = true;
}
if(valid13){
if(data.requestId !== undefined){
let data77 = data.requestId;
const _errs166 = errors;
if(errors === _errs166){
if(typeof data77 === "string"){
if(data77.length > 64){
const err204 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/12/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err204];
}
else {
vErrors.push(err204);
}
errors++;
}
else {
if(data77.length < 1){
const err205 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/12/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err205];
}
else {
vErrors.push(err205);
}
errors++;
}
}
}
else {
const err206 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/12/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err206];
}
else {
vErrors.push(err206);
}
errors++;
}
}
var valid13 = _errs166 === errors;
}
else {
var valid13 = true;
}
if(valid13){
if(data.sessionId !== undefined){
let data78 = data.sessionId;
const _errs168 = errors;
if(errors === _errs168){
if(typeof data78 === "string"){
if(data78.length > 128){
const err207 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/12/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err207];
}
else {
vErrors.push(err207);
}
errors++;
}
else {
if(data78.length < 1){
const err208 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/12/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err208];
}
else {
vErrors.push(err208);
}
errors++;
}
}
}
else {
const err209 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/12/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err209];
}
else {
vErrors.push(err209);
}
errors++;
}
}
var valid13 = _errs168 === errors;
}
else {
var valid13 = true;
}
if(valid13){
if(data.generation !== undefined){
let data79 = data.generation;
const _errs170 = errors;
if(!(((typeof data79 == "number") && (!(data79 % 1) && !isNaN(data79))) && (isFinite(data79)))){
const err210 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/12/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err210];
}
else {
vErrors.push(err210);
}
errors++;
}
if(errors === _errs170){
if((typeof data79 == "number") && (isFinite(data79))){
if(data79 > 2147483647 || isNaN(data79)){
const err211 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/12/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err211];
}
else {
vErrors.push(err211);
}
errors++;
}
else {
if(data79 < 1 || isNaN(data79)){
const err212 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/12/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err212];
}
else {
vErrors.push(err212);
}
errors++;
}
}
}
}
var valid13 = _errs170 === errors;
}
else {
var valid13 = true;
}
if(valid13){
if(data.token !== undefined){
let data80 = data.token;
const _errs172 = errors;
if(errors === _errs172){
if(typeof data80 === "string"){
if(data80.length > 128){
const err213 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/12/properties/token/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err213];
}
else {
vErrors.push(err213);
}
errors++;
}
else {
if(data80.length < 1){
const err214 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/12/properties/token/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err214];
}
else {
vErrors.push(err214);
}
errors++;
}
}
}
else {
const err215 = {instancePath:instancePath+"/token",schemaPath:"#/oneOf/12/properties/token/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err215];
}
else {
vErrors.push(err215);
}
errors++;
}
}
var valid13 = _errs172 === errors;
}
else {
var valid13 = true;
}
if(valid13){
if(data.reason !== undefined){
let data81 = data.reason;
const _errs174 = errors;
if(errors === _errs174){
if(typeof data81 === "string"){
if(data81.length > 128){
const err216 = {instancePath:instancePath+"/reason",schemaPath:"#/oneOf/12/properties/reason/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err216];
}
else {
vErrors.push(err216);
}
errors++;
}
else {
if(data81.length < 1){
const err217 = {instancePath:instancePath+"/reason",schemaPath:"#/oneOf/12/properties/reason/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err217];
}
else {
vErrors.push(err217);
}
errors++;
}
}
}
else {
const err218 = {instancePath:instancePath+"/reason",schemaPath:"#/oneOf/12/properties/reason/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err218];
}
else {
vErrors.push(err218);
}
errors++;
}
}
var valid13 = _errs174 === errors;
}
else {
var valid13 = true;
}
}
}
}
}
}
}
}
}
}
else {
const err219 = {instancePath,schemaPath:"#/oneOf/12/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err219];
}
else {
vErrors.push(err219);
}
errors++;
}
}
var _valid0 = _errs161 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 12];
}
else {
if(_valid0){
valid0 = true;
passing0 = 12;
}
const _errs176 = errors;
if(errors === _errs176){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing13;
if((((((data.version === undefined) && (missing13 = "version")) || ((data.type === undefined) && (missing13 = "type"))) || ((data.requestId === undefined) && (missing13 = "requestId"))) || ((data.sessionId === undefined) && (missing13 = "sessionId"))) || ((data.generation === undefined) && (missing13 = "generation"))){
const err220 = {instancePath,schemaPath:"#/oneOf/13/required",keyword:"required",params:{missingProperty: missing13},message:"must have required property '"+missing13+"'"};
if(vErrors === null){
vErrors = [err220];
}
else {
vErrors.push(err220);
}
errors++;
}
else {
const _errs178 = errors;
for(const key13 in data){
if(!(((((key13 === "version") || (key13 === "type")) || (key13 === "requestId")) || (key13 === "sessionId")) || (key13 === "generation"))){
const err221 = {instancePath,schemaPath:"#/oneOf/13/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key13},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err221];
}
else {
vErrors.push(err221);
}
errors++;
break;
}
}
if(_errs178 === errors){
if(data.version !== undefined){
const _errs179 = errors;
if(1 !== data.version){
const err222 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/13/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err222];
}
else {
vErrors.push(err222);
}
errors++;
}
var valid14 = _errs179 === errors;
}
else {
var valid14 = true;
}
if(valid14){
if(data.type !== undefined){
const _errs180 = errors;
if("signal-offline" !== data.type){
const err223 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/13/properties/type/const",keyword:"const",params:{allowedValue: "signal-offline"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err223];
}
else {
vErrors.push(err223);
}
errors++;
}
var valid14 = _errs180 === errors;
}
else {
var valid14 = true;
}
if(valid14){
if(data.requestId !== undefined){
let data84 = data.requestId;
const _errs181 = errors;
if(errors === _errs181){
if(typeof data84 === "string"){
if(data84.length > 64){
const err224 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/13/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err224];
}
else {
vErrors.push(err224);
}
errors++;
}
else {
if(data84.length < 1){
const err225 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/13/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err225];
}
else {
vErrors.push(err225);
}
errors++;
}
}
}
else {
const err226 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/13/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err226];
}
else {
vErrors.push(err226);
}
errors++;
}
}
var valid14 = _errs181 === errors;
}
else {
var valid14 = true;
}
if(valid14){
if(data.sessionId !== undefined){
let data85 = data.sessionId;
const _errs183 = errors;
if(errors === _errs183){
if(typeof data85 === "string"){
if(data85.length > 128){
const err227 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/13/properties/sessionId/maxLength",keyword:"maxLength",params:{limit: 128},message:"must NOT have more than 128 characters"};
if(vErrors === null){
vErrors = [err227];
}
else {
vErrors.push(err227);
}
errors++;
}
else {
if(data85.length < 1){
const err228 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/13/properties/sessionId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err228];
}
else {
vErrors.push(err228);
}
errors++;
}
}
}
else {
const err229 = {instancePath:instancePath+"/sessionId",schemaPath:"#/oneOf/13/properties/sessionId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err229];
}
else {
vErrors.push(err229);
}
errors++;
}
}
var valid14 = _errs183 === errors;
}
else {
var valid14 = true;
}
if(valid14){
if(data.generation !== undefined){
let data86 = data.generation;
const _errs185 = errors;
if(!(((typeof data86 == "number") && (!(data86 % 1) && !isNaN(data86))) && (isFinite(data86)))){
const err230 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/13/properties/generation/type",keyword:"type",params:{type: "integer"},message:"must be integer"};
if(vErrors === null){
vErrors = [err230];
}
else {
vErrors.push(err230);
}
errors++;
}
if(errors === _errs185){
if((typeof data86 == "number") && (isFinite(data86))){
if(data86 > 2147483647 || isNaN(data86)){
const err231 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/13/properties/generation/maximum",keyword:"maximum",params:{comparison: "<=", limit: 2147483647},message:"must be <= 2147483647"};
if(vErrors === null){
vErrors = [err231];
}
else {
vErrors.push(err231);
}
errors++;
}
else {
if(data86 < 1 || isNaN(data86)){
const err232 = {instancePath:instancePath+"/generation",schemaPath:"#/oneOf/13/properties/generation/minimum",keyword:"minimum",params:{comparison: ">=", limit: 1},message:"must be >= 1"};
if(vErrors === null){
vErrors = [err232];
}
else {
vErrors.push(err232);
}
errors++;
}
}
}
}
var valid14 = _errs185 === errors;
}
else {
var valid14 = true;
}
}
}
}
}
}
}
}
else {
const err233 = {instancePath,schemaPath:"#/oneOf/13/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err233];
}
else {
vErrors.push(err233);
}
errors++;
}
}
var _valid0 = _errs176 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 13];
}
else {
if(_valid0){
valid0 = true;
passing0 = 13;
}
const _errs187 = errors;
if(errors === _errs187){
if(data && typeof data == "object" && !Array.isArray(data)){
let missing14;
if(((((data.version === undefined) && (missing14 = "version")) || ((data.type === undefined) && (missing14 = "type"))) || ((data.requestId === undefined) && (missing14 = "requestId"))) || ((data.code === undefined) && (missing14 = "code"))){
const err234 = {instancePath,schemaPath:"#/oneOf/14/required",keyword:"required",params:{missingProperty: missing14},message:"must have required property '"+missing14+"'"};
if(vErrors === null){
vErrors = [err234];
}
else {
vErrors.push(err234);
}
errors++;
}
else {
const _errs189 = errors;
for(const key14 in data){
if(!((((key14 === "version") || (key14 === "type")) || (key14 === "requestId")) || (key14 === "code"))){
const err235 = {instancePath,schemaPath:"#/oneOf/14/additionalProperties",keyword:"additionalProperties",params:{additionalProperty: key14},message:"must NOT have additional properties"};
if(vErrors === null){
vErrors = [err235];
}
else {
vErrors.push(err235);
}
errors++;
break;
}
}
if(_errs189 === errors){
if(data.version !== undefined){
const _errs190 = errors;
if(1 !== data.version){
const err236 = {instancePath:instancePath+"/version",schemaPath:"#/oneOf/14/properties/version/const",keyword:"const",params:{allowedValue: 1},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err236];
}
else {
vErrors.push(err236);
}
errors++;
}
var valid15 = _errs190 === errors;
}
else {
var valid15 = true;
}
if(valid15){
if(data.type !== undefined){
const _errs191 = errors;
if("error" !== data.type){
const err237 = {instancePath:instancePath+"/type",schemaPath:"#/oneOf/14/properties/type/const",keyword:"const",params:{allowedValue: "error"},message:"must be equal to constant"};
if(vErrors === null){
vErrors = [err237];
}
else {
vErrors.push(err237);
}
errors++;
}
var valid15 = _errs191 === errors;
}
else {
var valid15 = true;
}
if(valid15){
if(data.requestId !== undefined){
let data89 = data.requestId;
const _errs192 = errors;
if(errors === _errs192){
if(typeof data89 === "string"){
if(data89.length > 64){
const err238 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/14/properties/requestId/maxLength",keyword:"maxLength",params:{limit: 64},message:"must NOT have more than 64 characters"};
if(vErrors === null){
vErrors = [err238];
}
else {
vErrors.push(err238);
}
errors++;
}
else {
if(data89.length < 1){
const err239 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/14/properties/requestId/minLength",keyword:"minLength",params:{limit: 1},message:"must NOT have fewer than 1 characters"};
if(vErrors === null){
vErrors = [err239];
}
else {
vErrors.push(err239);
}
errors++;
}
}
}
else {
const err240 = {instancePath:instancePath+"/requestId",schemaPath:"#/oneOf/14/properties/requestId/type",keyword:"type",params:{type: "string"},message:"must be string"};
if(vErrors === null){
vErrors = [err240];
}
else {
vErrors.push(err240);
}
errors++;
}
}
var valid15 = _errs192 === errors;
}
else {
var valid15 = true;
}
if(valid15){
if(data.code !== undefined){
let data90 = data.code;
const _errs194 = errors;
if(!(((((((((((data90 === "INVALID_MESSAGE") || (data90 === "UNSUPPORTED_VERSION")) || (data90 === "EXPIRED_CODE")) || (data90 === "BUSY")) || (data90 === "UNAUTHORIZED")) || (data90 === "STALE_SESSION")) || (data90 === "INVALID_STATE")) || (data90 === "RATE_LIMITED")) || (data90 === "SIGNAL_OVERFLOW")) || (data90 === "UNSUPPORTED_MEDIA")) || (data90 === "TIMEOUT"))){
const err241 = {instancePath:instancePath+"/code",schemaPath:"#/oneOf/14/properties/code/enum",keyword:"enum",params:{allowedValues: schema11.oneOf[14].properties.code.enum},message:"must be equal to one of the allowed values"};
if(vErrors === null){
vErrors = [err241];
}
else {
vErrors.push(err241);
}
errors++;
}
var valid15 = _errs194 === errors;
}
else {
var valid15 = true;
}
}
}
}
}
}
}
else {
const err242 = {instancePath,schemaPath:"#/oneOf/14/type",keyword:"type",params:{type: "object"},message:"must be object"};
if(vErrors === null){
vErrors = [err242];
}
else {
vErrors.push(err242);
}
errors++;
}
}
var _valid0 = _errs187 === errors;
if(_valid0 && valid0){
valid0 = false;
passing0 = [passing0, 14];
}
else {
if(_valid0){
valid0 = true;
passing0 = 14;
}
}
}
}
}
}
}
}
}
}
}
}
}
}
}
if(!valid0){
const err243 = {instancePath,schemaPath:"#/oneOf",keyword:"oneOf",params:{passingSchemas: passing0},message:"must match exactly one schema in oneOf"};
if(vErrors === null){
vErrors = [err243];
}
else {
vErrors.push(err243);
}
errors++;
validate10.errors = vErrors;
return false;
}
else {
errors = _errs0;
if(vErrors !== null){
if(_errs0){
vErrors.length = _errs0;
}
else {
vErrors = null;
}
}
}
validate10.errors = vErrors;
return errors === 0;
}
