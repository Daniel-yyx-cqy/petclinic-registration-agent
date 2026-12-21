"""Expose only the PetClinic registration rule lookup over MCP stdio."""

import os
import re
from typing import Annotated, Literal

import httpx
from mcp.server.fastmcp import FastMCP
from mcp.server.fastmcp.exceptions import ToolError
from mcp.types import ToolAnnotations
from pydantic import BaseModel, Field, ValidationError


def configured_port() -> int:
    value = os.environ.get("PETCLINIC_PORT", "8080")
    if not re.fullmatch(r"[0-9]{1,5}", value) or not 1 <= int(value) <= 65535:
        raise ValueError("PETCLINIC_PORT must be an integer from 1 to 65535")
    return int(value)


ENDPOINT = f"http://127.0.0.1:{configured_port()}/chat/registration-rules"
mcp = FastMCP("PetClinic Registration Rules", log_level="WARNING")


class Rule(BaseModel):
    id: str
    title: str
    text: str


class RuleAnswer(BaseModel):
    answer: str
    mode: Literal["hybrid", "lexical"]
    sources: list[Rule]
    status: Literal["answered", "abstained", "evidence"]


@mcp.tool(annotations=ToolAnnotations(readOnlyHint=True, destructiveHint=False, openWorldHint=False))
async def lookup_registration_rules(
    question: Annotated[str, Field(min_length=1, max_length=300)],
) -> RuleAnswer:
    """查询登记资料、草稿有效期和确认规则。只读，不办理登记。请依据 status 区分答复、拒答和候选原文。"""
    # Match the Java endpoint's String.length(), including supplementary characters.
    if not question.strip() or len(question.encode("utf-16-le")) > 600:
        raise ToolError("问题不能为空，长度上限为 300 个 UTF-16 代码单元。")
    try:
        # A fresh client cannot reuse another caller's cookies.
        async with httpx.AsyncClient(trust_env=False, follow_redirects=False, timeout=60) as client:
            response = await client.post(
                ENDPOINT,
                headers={"Content-Type": "text/plain;charset=UTF-8", "Accept": "application/json"},
                content=question.encode("utf-8"),
            )
            response.raise_for_status()
            return RuleAnswer.model_validate_json(response.content)
    except httpx.HTTPError:
        raise ToolError("登记规则查询失败，请检查本机 PetClinic 服务和端口。") from None
    except ValidationError:
        raise ToolError("登记规则服务的返回格式不符合约定。") from None


if __name__ == "__main__":
    mcp.run(transport="stdio")
