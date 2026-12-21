"""Exercise tool discovery and a real read-only lookup through a stdio subprocess."""

import asyncio
import json
import os
import sys
from pathlib import Path

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client


async def main() -> None:
    params = StdioServerParameters(
        command=sys.executable,
        args=["-B", str(Path(__file__).with_name("server.py").resolve())],
        env={"PETCLINIC_PORT": os.environ.get("PETCLINIC_PORT", "8080")},
    )
    async with stdio_client(params) as (read, write), ClientSession(read, write) as session:
        await session.initialize()
        tools = (await session.list_tools()).tools
        assert [tool.name for tool in tools] == ["lookup_registration_rules"]
        tool = tools[0]
        assert tool.annotations and tool.annotations.readOnlyHint
        assert list(tool.inputSchema["properties"]) == ["question"]
        print("tools/list", tool.name, "readOnlyHint=true")

        result = await session.call_tool(tool.name, {"question": "草稿过期了怎么办？"})
        assert not result.isError, result.content
        answer = result.structuredContent
        assert answer and set(answer) == {"answer", "mode", "sources", "status"}
        print("tools/call", json.dumps(answer, ensure_ascii=False))
        assert any(source["id"] == "R02" for source in answer["sources"]), "Missing expiry rule R02"

        for invalid in ("   ", "问" * 301, "🐾" * 151):
            rejected = await session.call_tool(tool.name, {"question": invalid})
            assert rejected.isError, "Invalid question unexpectedly accepted"
        print("Blank and overlong questions rejected")


if __name__ == "__main__":
    asyncio.run(main())
